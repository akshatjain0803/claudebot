// =====================================================================
//  ClaudeBot firmware v2.1  -  body, reflexes and senses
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
//    G1/G0 edge guard on/off (stops forward moves at a table edge / stairs)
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
const int STOP_CM = 15;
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

bool lifted = false;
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
    if (edgeGuard) { String e = edgeSide(); if (e.length()) { stopAll(); reply("STOP edge " + e); return; } }
    int d = readDistance();
    if (d > 0 && d < STOP_CM) { stopAll(); reply("STOP obstacle " + String(d) + "cm"); return; }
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
  if (moveCmd == 'F' && edgeGuard) {
    String e = edgeSide();
    if (e.length()) { stopAll(); setMotors(-1, -1, targetDuty()); delay(120); stopAll(); reply("STOP edge " + e); return; }
  }

  unsigned long t = now - moveStart;
  int duty = targetDuty();
  if (t < RAMP_MS) duty = (int)((long)duty * (40 + 60 * t / RAMP_MS) / 100);
  setMotors(curL, curR, duty);

  if (moveCmd == 'F' && now - lastDistCheck > 60) {
    lastDistCheck = now;
    int d = readDistance();
    if (d > 0 && d < STOP_CM) { stopAll(); reply("STOP obstacle " + String(d) + "cm"); }
  }
}

// picked up / put down detection (both sensors lose the floor while not moving)
void watchLift() {
  if (moving) return;
  bool nowLifted = !floorL() && !floorR();
  unsigned long now = millis();
  if (nowLifted != lifted) {
    if (liftChangeAt == 0) liftChangeAt = now;
    else if (now - liftChangeAt > 300) { lifted = nowLifted; liftChangeAt = 0; reply(lifted ? "LIFTED" : "LANDED"); }
  } else liftChangeAt = 0;
}

void doScan() {
  stopAll();
  const int angles[5] = {150, 120, 90, 60, 30};
  String out = "SCAN";
  for (int i = 0; i < 5; i++) { head.write(angles[i]); delay(250); out += " " + String(angles[i]) + ":" + String(readDistance()); }
  head.write(90);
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
  char k = toupper(c[0]);
  int v = c.length() > 1 ? c.substring(1).toInt() : 0;
  switch (k) {
    case 'F': case 'B': case 'L': case 'R': startMove(k, v); break;
    case 'S': stopAll(); reply("OK S"); break;
    case 'V': speedPct = constrain(v, 20, 100); reply("OK V" + String(speedPct)); break;
    case 'H': head.write(constrain(v, 0, 180)); reply("OK H" + String(constrain(v, 0, 180))); break;
    case 'U': sensorOn = (v != 0); reply(String("OK U") + (sensorOn ? "1" : "0")); break;
    case 'G': edgeGuard = (v != 0); reply(String("OK G") + (edgeGuard ? "1" : "0")); break;
    case 'K': learnFloor(); break;
    case 'D': reply("DIST " + String(readDistance())); break;
    case 'C': doScan(); break;
    case 'P':
      reply("SENS irL=" + String(digitalRead(IR_L)) + " irR=" + String(digitalRead(IR_R)) +
            " floorL=" + String(floorL()) + " floorR=" + String(floorR()) +
            " dist=" + String(readDistance()));
      break;
    case '?':
      reply(String("STATUS v2.1 moving=") + (moving ? "1" : "0") + " speed=" + String(speedPct) +
            " dist=" + String(readDistance()) + " edge=" + (edgeSide().length() ? edgeSide() : "none") +
            " guard=" + (edgeGuard ? "1" : "0"));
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
  head.attach(HEAD_PIN);
  head.write(90);
  Serial.begin(9600);
  bt.begin(9600);
  reply("CLAUDEBOT v2.1 ready");
}

void loop() {
  readStream(Serial, usbBuf);
  readStream(bt, btBuf);
  updateMotion();
  watchLift();
}
