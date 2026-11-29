// =====================================================================
//  ClaudeBot firmware v2.9  -  body, reflexes and senses
//  Board: Arduino Uno + Roinco L293D motor shield + HC-05 + SG90 servo
//
//  Wiring:
//    Left motor  : D2 (dir) + D3 (PWM)        Right motor : D4 (dir) + D5 (PWM)
//    HC-05       : TXD -> D7, RXD -> D8, 9600 baud, PIN 1234
//    Head servo  : D9
//    Ultrasonic  : TRIG -> D11, ECHO -> D12
//    Edge (IR)   : left OUT -> D13, right OUT -> D10   (sensors look at the floor)
//
//  Commands (one per line, Bluetooth or USB):
//    F<ms> B<ms> L<ms> R<ms>   move (auto-stop, max 3000 ms)
//    S stop   V<20-100> speed %   H<0-180> head angle
//    D distance cm   C scan (5 angles)   U1/U0 ultrasonic on/off
//    P probe: raw sensor readings  ->  "SENS irL=0 irR=0 floorL=1 floorR=1 dist=34"
//    K learn floor: hold robot ON the floor, send K -> saves what "floor" looks like
//    G1/G0 edge guard on/off (saved - v2.9)
//    I0/I1     IR modules as floor-edge sensors (0, default) or as front-corner bumpers (1) - saved
//    M<duty>   weakest wheel PWM that still moves (default 115) - saved
//    Q1/Q0     head sweep while driving on/off (looks left / ahead / right to avoid side bumps).
//              Off at power-up; the phone turns it on for roam and off for follow.
//    Y<+-deg>  nudge the head's "straight ahead" position (saved), e.g. Y-5 / Y5
//    W<l>,<r>  continuous drive, wheel speeds -100..100 (e.g. W60,40). Must be repeated at least every
//              700 ms or the robot stops (used by follow / roam modes on the phone). Each W is answered
//              with "T <ahead> <left> <right> <floorL><floorR>" (cm, -1 = nothing; answer-only, so we never talk while the phone talks:
//              SoftwareSerial can't send and receive at the same time). W0,0 = stop. (stops forward moves at a table edge / stairs)
//              Optional checksum: W60,40*<x> where x = XOR of the bytes of "W60,40" in decimal. A W with a wrong
//              checksum (garbled by Bluetooth) is dropped instead of driving the wheels at the wrong speed.
//              A new forward drive is refused ("STOP obstacle Ncm") if something is already within 22 cm.
//    ?  status
//  Spontaneous lines:  STOP obstacle Ncm | STOP edge L/R/LR | LIFTED | LANDED
// =====================================================================

#include <SoftwareSerial.h>
#include <Servo.h>
#include <EEPROM.h>

SoftwareSerial bt(7, 8);
Servo head;

const int L_DIR = 2, L_PWM = 3;
const int R_DIR = 4, R_PWM = 5;
const int HEAD_PIN = 9;
const int TRIG_PIN = 11, ECHO_PIN = 12;
const int IR_L = 13, IR_R = 10;

int speedPct = 60;
bool sensorOn = true;
bool edgeGuard = true;
const int STOP_CM = 15;          // timed moves
const int DRIVE_STOP_CM = 22;    // continuous drive (follow / roam) goes faster, so stop earlier
int headCenter = 90;             // servo angle that points the sensor straight ahead (saved in EEPROM)
unsigned long headDetachAt = 0;
const int EE_HEAD = 3;
const int EE_IRMODE = 4, EE_MINDUTY = 5, EE_GUARD = 6;

// v2.8: gentle power. Sudden full-power starts and reverse "brakes" pull the battery voltage down -> the
// Bluetooth module drops out, the wheels slip on smooth floors. Wheel power now ramps (slew limit).
int minDuty = 115;               // weakest PWM that still turns the wheels (below it motors just hum)
int outL = 0, outR = 0;          // what the wheels actually get now (-100..100), moves toward wL / wR
unsigned long lastSlew = 0;
const int SLEW_STEP = 12;        // max % change per 20 ms -> 0 to 100% in ~170 ms
// IR modules: 0 = pointing down (edge / cliff sensors), 1 = pointing forward-out at the front corners (bumpers)
byte irMode = 0;
const unsigned long MAX_MOVE_MS = 3000;
const unsigned long RAMP_MS = 150;

// floor level for each IR sensor (what it reads when it sees floor). Most modules: LOW.
int floorLevelL = LOW, floorLevelR = LOW;
const int EE_MAGIC = 0, EE_L = 1, EE_R = 2;

int curL = 0, curR = 0;
unsigned long moveStart = 0, moveEnd = 0;
bool moving = false;
char moveCmd = 'S';
unsigned long lastDistCheck = 0;
String usbBuf = "", btBuf = "";

int edgeHits = 0, obstacleHits = 0;
unsigned long lastEdgeCheck = 0;
bool lifted = false;

// continuous drive (follow / roam)
bool driveMode = false;
int wL = 0, wR = 0;
unsigned long driveUntil = 0, lastTele = 0, lastDriveDist = 0;
int lastDist = -1, lastValidDist = -1;
// head sweep while driving: ahead, left, ahead, right
bool sweepOn = false;
// Mostly ahead, with a short glance to each side: ahead, ahead, left, ahead, ahead, right.
// Smaller angles + slower steps than v2.6 (which swung 45 deg every 120 ms and read the sensor mid-swing).
const int SWEEP_N = 6;
const int SWEEP[SWEEP_N] = {90, 90, 120, 90, 90, 60};
const unsigned long SWEEP_GAP_MS = 180;          // time for the servo to arrive and settle before we read
const int HOLD_CM = 80;                          // a sudden "no echo" after something this close = still blocked
const unsigned long HOLD_MS = 1000;
const int SIDE_STOP_CM = 16;     // robot is wide (wires): keep more room at the sides
int sweepIdx = 0;
int distL = -1, distR = -1;
unsigned long lastValidAt = 0;
unsigned long liftChangeAt = 0;

void reply(const String &s) { Serial.println(s); bt.println(s); }

void driveMotor(int dirPin, int pwmPin, int dir, int duty) {
  if (dir == 0 || duty == 0) { digitalWrite(dirPin, LOW); analogWrite(pwmPin, 0); }
  else if (dir > 0) { digitalWrite(dirPin, HIGH); analogWrite(pwmPin, 255 - duty); }
  else { digitalWrite(dirPin, LOW); analogWrite(pwmPin, duty); }
}
void setMotors(int l, int r, int duty) { driveMotor(L_DIR, L_PWM, l, duty); driveMotor(R_DIR, R_PWM, r, duty); }
int targetDuty() { return map(constrain(speedPct, 0, 100), 0, 100, 0, 255); }
void stopAll() { setMotors(0, 0, 0); curL = curR = 0; moving = false; moveCmd = 'S'; }

// ---- senses ----
int readDistance() {
  if (!sensorOn) return -1;
  digitalWrite(TRIG_PIN, LOW);  delayMicroseconds(3);
  digitalWrite(TRIG_PIN, HIGH); delayMicroseconds(10);
  digitalWrite(TRIG_PIN, LOW);
  unsigned long us = pulseIn(ECHO_PIN, HIGH, 25000UL);
  if (us == 0) return -1;            // nothing in range (or sensor missing)
  return (int)(us / 58UL);
}
bool floorL() { return digitalRead(IR_L) == floorLevelL; }
bool floorR() { return digitalRead(IR_R) == floorLevelR; }
// edge must be seen 3 times in a row (filters motor noise / shiny spots)
String steadyEdge() {
  String e = edgeSide();
  for (int i = 0; i < 2 && e.length(); i++) { delay(5); if (edgeSide() != e) return ""; }
  return e;
}
String edgeInfo(const String &e) {
  return e + " (irL=" + String(digitalRead(IR_L)) + " irR=" + String(digitalRead(IR_R)) + ")";
}
bool realObstacle(int d) { return d >= 2 && d < STOP_CM; }   // 0-1 cm = bogus echo
bool driveObstacle(int d) { return d >= 2 && d < DRIVE_STOP_CM; }

// The servo is only powered while it moves, then released: this stops the jitter that Bluetooth
// traffic causes and saves power. angle 90 = straight ahead (corrected by headCenter).
void lookTo(int angle) {
  int a = constrain(angle + (headCenter - 90), 0, 180);
  head.write(a);                                   // set the angle first, so attaching doesn't twitch
  if (!head.attached()) head.attach(HEAD_PIN);
  headDetachAt = millis() + 450;
}
void updateHead() {
  if (headDetachAt && (long)(millis() - headDetachAt) >= 0) { head.detach(); headDetachAt = 0; }
}
String edgeSide() {
  bool l = !floorL(), r = !floorR();
  if (l && r) return "LR";
  if (l) return "L";
  if (r) return "R";
  return "";
}

// ---- motion ----
void startMove(char k, int ms) {
  if (ms <= 0) ms = 500;
  if ((unsigned long)ms > MAX_MOVE_MS) ms = MAX_MOVE_MS;
  int l = 0, r = 0;
  switch (k) {
    case 'F': l = 1;  r = 1;  break;
    case 'B': l = -1; r = -1; break;
    case 'L': l = -1; r = 1;  break;
    case 'R': l = 1;  r = -1; break;
  }
  if (k == 'F') {
    if (edgeGuard) { String e = steadyEdge(); if (e.length()) { stopAll(); reply("STOP edge " + edgeInfo(e)); return; } }
    int d = readDistance();
    if (realObstacle(d)) { delay(30); int d2 = readDistance(); if (realObstacle(d2)) { stopAll(); reply("STOP obstacle " + String(d2) + "cm"); return; } }
    edgeHits = 0; obstacleHits = 0;
  }
  curL = l; curR = r; moveCmd = k;
  moveStart = millis(); moveEnd = moveStart + ms; moving = true;
  reply("OK " + String(k) + String(ms) + " speed=" + String(speedPct));
}

void updateMotion() {
  if (!moving) return;
  unsigned long now = millis();
  if ((long)(now - moveEnd) >= 0) { stopAll(); reply("DONE"); return; }

  // edge check every loop: falling off a table is fast
  if (moveCmd == 'F' && edgeGuard && now - lastEdgeCheck >= 8) {
    lastEdgeCheck = now;
    String e = edgeSide();
    edgeHits = e.length() ? edgeHits + 1 : 0;
    if (edgeHits >= 3) { stopAll(); setMotors(-1, -1, targetDuty()); delay(120); stopAll(); edgeHits = 0; reply("STOP edge " + edgeInfo(e)); return; }
  }

  unsigned long t = now - moveStart;
  int duty = targetDuty();
  if (t < RAMP_MS) duty = (int)((long)duty * (40 + 60 * t / RAMP_MS) / 100);
  setMotors(curL, curR, duty);

  if (moveCmd == 'F' && now - lastDistCheck > 60) {
    lastDistCheck = now;
    int d = readDistance();
    obstacleHits = realObstacle(d) ? obstacleHits + 1 : 0;
    if (obstacleHits >= 2) { stopAll(); obstacleHits = 0; reply("STOP obstacle " + String(d) + "cm"); }
  }
}

void setWheel(int dirPin, int pwmPin, int pct) {
  // 1..100 % -> minDuty..255, so any non-zero command really moves instead of humming in place
  int a = constrain(abs(pct), 0, 100);
  int duty = a == 0 ? 0 : map(a, 1, 100, minDuty, 255);
  driveMotor(dirPin, pwmPin, pct > 0 ? 1 : (pct < 0 ? -1 : 0), duty);
}

int slewTo(int cur, int target) {
  if (target == 0 || (cur > 0) != (target > 0)) {          // stopping or reversing: drop to 0 first, quickly
    if (cur == 0) return target == 0 ? 0 : (target > 0 ? min(target, SLEW_STEP * 2) : max(target, -SLEW_STEP * 2));
    return abs(cur) <= SLEW_STEP * 3 ? 0 : cur - (cur > 0 ? SLEW_STEP * 3 : -SLEW_STEP * 3);
  }
  if (abs(target - cur) <= SLEW_STEP) return target;
  return cur + (target > cur ? SLEW_STEP : -SLEW_STEP);
}

// Brief reverse pulse so the robot stops where it is instead of coasting on into the wall.
void brake() {
  // short, soft reverse pulse (a hard one dips the battery and resets the Bluetooth module)
  int l = outL > 20 ? -30 : (outL < -20 ? 30 : 0);
  int r = outR > 20 ? -30 : (outR < -20 ? 30 : 0);
  setWheel(L_DIR, L_PWM, l); setWheel(R_DIR, R_PWM, r);
  delay(45);
}

// hardStop = brake first (obstacle / side bump). Not a default argument: the Arduino IDE's
// auto-generated prototypes don't cope well with those.
void endDriveEx(const String &why, bool hardStop) {
  bool was = driveMode;
  if (was && hardStop) brake();
  driveMode = false; wL = wR = 0; outL = outR = 0;
  setMotors(0, 0, 0);
  if (was && sweepOn) { sweepIdx = 0; lookTo(90); }     // look ahead again, servo releases itself
  lastDriveDist = millis();                              // next drive waits a moment before its first reading
  if (why.length()) reply(why);
}
void endDrive(const String &why) { endDriveEx(why, false); }

void startDrive(const String &args) {
  int comma = args.indexOf(',');
  int l = constrain(args.substring(0, comma < 0 ? args.length() : comma).toInt(), -100, 100);
  int r = comma < 0 ? l : constrain(args.substring(comma + 1).toInt(), -100, 100);
  if (moving) stopAll();
  if (l == 0 && r == 0) { endDrive(""); return; }
  bool fwd = (l + r) > 0;
  if (!driveMode) {                       // first command: refuse to start forward into an edge / obstacle
    edgeHits = 0; obstacleHits = 0;
    if (fwd && edgeGuard && irMode == 0) { String e = steadyEdge(); if (e.length()) { reply("STOP edge " + edgeInfo(e)); return; } }
    if (fwd && irMode == 1) { String e = steadyEdge(); if (e.length() == 1) { reply("STOP side " + e + " corner"); return; } if (e == "LR") { reply("STOP obstacle corners"); return; } }
    if (fwd) {                            // v2.6 only checked edges here, so after an obstacle stop the next W drove into it again
      int d = readDistance();
      lastDist = d;                       // so the first "T" reply carries a fresh reading, not one from the last drive
      if (driveObstacle(d)) { delay(30); int d2 = readDistance(); if (driveObstacle(d2)) { lastDist = d2; reply("STOP obstacle " + String(d2) + "cm"); return; } }
    }
  }
  wL = l; wR = r;
  driveMode = true;
  driveUntil = millis() + 700;
  reply("T " + String(lastDist) + " " + String(distL) + " " + String(distR) + " " + String(floorL() ? 1 : 0) + String(floorR() ? 1 : 0));
}

void updateDrive() {
  if (!driveMode) return;
  unsigned long now = millis();
  if ((long)(now - driveUntil) >= 0) { endDrive("DONE drive"); return; }
  bool fwd = (wL + wR) > 0;

  if (irMode == 0 && fwd && edgeGuard && now - lastEdgeCheck >= 8) {
    lastEdgeCheck = now;
    String e = edgeSide();
    edgeHits = e.length() ? edgeHits + 1 : 0;
    if (edgeHits >= 3) {
      setMotors(-1, -1, 160); delay(150);
      edgeHits = 0;
      endDrive("STOP edge " + edgeInfo(e));
      return;
    }
  }
  if (irMode == 1 && now - lastEdgeCheck >= 8) {
    // corner bumpers: stop when moving forward, or when turning toward the touching side
    lastEdgeCheck = now;
    String e = edgeSide();
    bool hitL = e.indexOf('L') >= 0, hitR = e.indexOf('R') >= 0;
    bool towardL = fwd || (wL < wR), towardR = fwd || (wR < wL);
    bool hit = (hitL && towardL) || (hitR && towardR);
    edgeHits = hit ? edgeHits + 1 : 0;
    if (edgeHits >= 2) {
      edgeHits = 0;
      endDriveEx(e == "LR" ? String("STOP obstacle corners") : String("STOP side ") + e + " corner", true);
      return;
    }
  }
  unsigned long gap = sweepOn ? SWEEP_GAP_MS : 70;  // sweeping: give the servo time to arrive and settle
  if (now - lastDriveDist >= gap) {
    lastDriveDist = now;
    int angle = sweepOn ? SWEEP[sweepIdx] : 90;
    int d = readDistance();
    if (angle == 90) {
      // A wall approached at an angle often reflects the sound away -> "no echo" (-1). If we were
      // already close to something a moment ago, treat a sudden -1 as "still blocked", not "clear".
      if (d < 0 && lastValidDist >= 2 && lastValidDist < HOLD_CM && now - lastValidAt < HOLD_MS) d = lastValidDist;
      if (d >= 2) { lastValidDist = d; lastValidAt = now; }
      lastDist = d;
      obstacleHits = (fwd && driveObstacle(lastDist)) ? obstacleHits + 1 : 0;
      if (obstacleHits >= (sweepOn ? 1 : 2)) { obstacleHits = 0; endDriveEx("STOP obstacle " + String(lastDist) + "cm", true); return; }
    } else {
      if (angle > 90) distL = d; else distR = d;
      if (fwd && d >= 2 && d < SIDE_STOP_CM) { endDriveEx(String("STOP side ") + (angle > 90 ? "L " : "R ") + String(d) + "cm", true); return; }
    }
    if (sweepOn) {
      int prev = SWEEP[sweepIdx];
      sweepIdx = (sweepIdx + 1) % SWEEP_N;
      if (SWEEP[sweepIdx] != prev) {                 // only drive the servo when the angle changes,
        lookTo(SWEEP[sweepIdx]);                     // then release it (less jitter from Bluetooth, less current)
        headDetachAt = millis() + 300;
      }
    }
  }
  if (now - lastSlew >= 20) {
    lastSlew = now;
    outL = slewTo(outL, wL);
    outR = slewTo(outR, wR);
  }
  setWheel(L_DIR, L_PWM, outL);
  setWheel(R_DIR, R_PWM, outR);
}

// picked up / put down detection (both sensors lose the floor while not moving)
void watchLift() {
  if (moving || driveMode || irMode == 1) return;         // bumper mode: the sensors don't look at the floor
  bool nowLifted = !floorL() && !floorR();
  unsigned long now = millis();
  if (nowLifted != lifted) {
    if (liftChangeAt == 0) liftChangeAt = now;
    else if (now - liftChangeAt > 300) { lifted = nowLifted; liftChangeAt = 0; reply(lifted ? "LIFTED" : "LANDED"); }
  } else liftChangeAt = 0;
}

void doScan() {
  if (driveMode) endDrive("");
  stopAll();
  const int angles[5] = {150, 120, 90, 60, 30};
  String out = "SCAN";
  for (int i = 0; i < 5; i++) { lookTo(angles[i]); delay(300); out += " " + String(angles[i]) + ":" + String(readDistance()); }
  lookTo(90);
  reply(out);
}

void learnFloor() {
  floorLevelL = digitalRead(IR_L);
  floorLevelR = digitalRead(IR_R);
  EEPROM.update(EE_MAGIC, 0x21); EEPROM.update(EE_L, floorLevelL); EEPROM.update(EE_R, floorLevelR);
  lifted = false;
  reply("OK K floorL=" + String(floorLevelL) + " floorR=" + String(floorLevelR));
}

void handle(String c) {
  c.trim();
  if (c.length() == 0) return;
  // Bytes can get garbled on SoftwareSerial. Rescue a drive command from the end of the line,
  // and silently drop other garbage (answering it only causes more collisions).
  int w = c.lastIndexOf('W');
  if (w > 0) c = c.substring(w);
  for (unsigned int i = 0; i < c.length(); i++) {
    char ch = c[i];
    if (ch < 32 || ch > 126) return;
  }
  int star = c.indexOf('*');
  if (star >= 0) {                        // checksum: XOR of every byte before '*'
    byte x = 0;
    for (int i = 0; i < star; i++) x ^= (byte)c[i];
    String tail = c.substring(star + 1);
    if (tail.length() == 0 || tail.toInt() != x) return;   // garbled: drop it silently
    c = c.substring(0, star);
  }
  char k = toupper(c[0]);
  int v = c.length() > 1 ? c.substring(1).toInt() : 0;
  switch (k) {
    case 'F': case 'B': case 'L': case 'R': if (driveMode) endDrive(""); startMove(k, v); break;
    case 'S': endDrive(""); stopAll(); reply("OK S"); break;
    case 'W': startDrive(c.substring(1)); break;
    case 'V': speedPct = constrain(v, 20, 100); reply("OK V" + String(speedPct)); break;
    case 'H': lookTo(constrain(v, 0, 180)); reply("OK H" + String(constrain(v, 0, 180))); break;
    case 'Q': sweepOn = (v != 0); if (!sweepOn) lookTo(90); reply(String("OK Q") + (sweepOn ? "1" : "0")); break;
    case 'Y':
      headCenter = constrain(headCenter + v, 40, 140);
      EEPROM.update(EE_HEAD, headCenter);
      lookTo(90);
      reply("OK Y center=" + String(headCenter));
      break;
    case 'U': sensorOn = (v != 0); reply(String("OK U") + (sensorOn ? "1" : "0")); break;
    case 'I':                                            // I0 = IR sensors look down (edges), I1 = corner bumpers
      irMode = v ? 1 : 0; EEPROM.update(EE_IRMODE, irMode);
      reply(String("OK I") + irMode); break;
    case 'M':                                            // M<60-200> = weakest PWM that still moves the wheels
      minDuty = constrain(v, 60, 200); EEPROM.update(EE_MINDUTY, minDuty);
      reply("OK M" + String(minDuty)); break;
    case 'G': edgeGuard = (v != 0); EEPROM.update(EE_GUARD, edgeGuard ? 1 : 2); reply(String("OK G") + (edgeGuard ? "1" : "0")); break;
    case 'K': learnFloor(); break;
    case 'D': reply("DIST " + String(readDistance())); break;
    case 'C': doScan(); break;
    case 'P':
      reply("SENS irL=" + String(digitalRead(IR_L)) + " irR=" + String(digitalRead(IR_R)) +
            " floorL=" + String(floorL()) + " floorR=" + String(floorR()) +
            " dist=" + String(readDistance()));
      break;
    case '?':
      reply(String("STATUS v2.9 moving=") + (moving ? "1" : "0") + " speed=" + String(speedPct) + " head=" + String(headCenter) +
            " dist=" + String(readDistance()) + " edge=" + (edgeSide().length() ? edgeSide() : "none") +
            " guard=" + (edgeGuard ? "1" : "0") + " ir=" + (irMode ? "bumper" : "edge") + " minduty=" + String(minDuty));
      break;
    default: reply("ERR " + c);
  }
}

void readStream(Stream &s, String &buf) {
  while (s.available()) {
    char ch = s.read();
    if (ch == '\n' || ch == '\r') { handle(buf); buf = ""; }
    else if (buf.length() < 24) buf += ch;
  }
}

void setup() {
  pinMode(L_DIR, OUTPUT); pinMode(L_PWM, OUTPUT);
  pinMode(R_DIR, OUTPUT); pinMode(R_PWM, OUTPUT);
  pinMode(TRIG_PIN, OUTPUT); pinMode(ECHO_PIN, INPUT);
  pinMode(IR_L, INPUT); pinMode(IR_R, INPUT);
  if (EEPROM.read(EE_MAGIC) == 0x21) { floorLevelL = EEPROM.read(EE_L) ? HIGH : LOW; floorLevelR = EEPROM.read(EE_R) ? HIGH : LOW; }
  stopAll();
  byte im = EEPROM.read(EE_IRMODE); irMode = (im == 1) ? 1 : 0;
  edgeGuard = EEPROM.read(EE_GUARD) != 2;                 // remembered: flat house without stairs can keep it off
  byte md = EEPROM.read(EE_MINDUTY); if (md >= 60 && md <= 200) minDuty = md;
  int hc = EEPROM.read(EE_HEAD);
  if (hc >= 40 && hc <= 140) headCenter = hc;
  lookTo(90);
  Serial.begin(9600);
  bt.begin(9600);
  reply("CLAUDEBOT v2.9 ready");
}

void loop() {
  readStream(Serial, usbBuf);
  readStream(bt, btBuf);
  updateMotion();
  updateDrive();
  updateHead();
  watchLift();
}
