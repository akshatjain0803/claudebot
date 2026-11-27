// =====================================================================
//  ClaudeBot firmware v2  -  body & reflexes
//  Board: Arduino Uno + Roinco L293D motor shield + HC-05 + SG90 servo
//
//  Wiring (as found on your robot):
//    Left motor  : D2 (dir) + D3 (PWM)        Right motor : D4 (dir) + D5 (PWM)
//    HC-05       : TXD -> D7, RXD -> D8, 9600 baud, PIN 1234
//    Head servo  : D9
//    Ultrasonic  : TRIG -> A0, ECHO -> A1  (optional; works without it)
//
//  Commands (one per line, from Bluetooth or USB):
//    F<ms>  forward        B<ms> backward      L<ms> spin left   R<ms> spin right
//    S      stop now       V<0-100> set speed %                  H<0-180> head angle
//    D      distance (cm)  C  scan (head sweeps, distances at 5 angles)
//    U1/U0  ultrasonic sensor on/off (off by default; distance = -1 when off)
//    ?      status
//  Replies are single lines: OK ..., DONE ..., STOP ..., DIST ..., SCAN ..., ERR ...
//
//  Safety:
//    * every move auto-stops after its duration (max 3000 ms)
//    * forward moves stop if an obstacle is closer than STOP_CM (needs sensor)
//    * motors ramp up gently to avoid power dips that reset the board
// =====================================================================

#include <SoftwareSerial.h>
#include <Servo.h>

SoftwareSerial bt(7, 8);   // RX=7 (HC-05 TXD), TX=8 (HC-05 RXD)
Servo head;

// ---- pins ----
const int L_DIR = 2, L_PWM = 3;
const int R_DIR = 4, R_PWM = 5;
const int HEAD_PIN = 9;
const int TRIG_PIN = A0, ECHO_PIN = A1;

// ---- tuning ----
int speedPct = 60;              // default speed cap (60% is safe on 9-12V)
bool sensorOn = false;          // enable with U1 once the ultrasonic sensor is plugged in
const int STOP_CM = 15;         // obstacle stop distance for forward moves
const unsigned long MAX_MOVE_MS = 3000;
const unsigned long RAMP_MS = 150;

// ---- state ----
int curL = 0, curR = 0;         // -1 back, 0 stop, +1 forward
unsigned long moveStart = 0, moveEnd = 0;
bool moving = false;
char moveCmd = 'S';
unsigned long lastDistCheck = 0;
String usbBuf = "", btBuf = "";

// ---------------------------------------------------------------------
void reply(const String &s) { Serial.println(s); bt.println(s); }

// Drive one motor. dir: -1/0/+1, duty: 0-255.
// Forward uses DIR=HIGH and inverted PWM (low pulse = drive), backward DIR=LOW, PWM=duty.
void driveMotor(int dirPin, int pwmPin, int dir, int duty) {
  if (dir == 0 || duty == 0) {
    digitalWrite(dirPin, LOW);
    analogWrite(pwmPin, 0);
  } else if (dir > 0) {
    digitalWrite(dirPin, HIGH);
    analogWrite(pwmPin, 255 - duty);
  } else {
    digitalWrite(dirPin, LOW);
    analogWrite(pwmPin, duty);
  }
}

void setMotors(int l, int r, int duty) {
  driveMotor(L_DIR, L_PWM, l, duty);
  driveMotor(R_DIR, R_PWM, r, duty);
}

int targetDuty() { return map(constrain(speedPct, 0, 100), 0, 100, 0, 255); }

void stopAll() {
  setMotors(0, 0, 0);
  curL = curR = 0;
  moving = false;
  moveCmd = 'S';
}

// ---------------------------------------------------------------------
// Ultrasonic distance in cm, or -1 if no sensor / no echo.
int readDistance() {
  if (!sensorOn) return -1;     // no sensor fitted: floating pins would give fake readings
  digitalWrite(TRIG_PIN, LOW);
  delayMicroseconds(3);
  digitalWrite(TRIG_PIN, HIGH);
  delayMicroseconds(10);
  digitalWrite(TRIG_PIN, LOW);
  unsigned long us = pulseIn(ECHO_PIN, HIGH, 25000UL);   // ~4 m max
  if (us == 0) return -1;
  return (int)(us / 58UL);
}

// ---------------------------------------------------------------------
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
    int d = readDistance();
    if (d > 0 && d < STOP_CM) { stopAll(); reply("STOP obstacle " + String(d) + "cm"); return; }
  }

  curL = l; curR = r; moveCmd = k;
  moveStart = millis();
  moveEnd = moveStart + ms;
  moving = true;
  reply("OK " + String(k) + String(ms) + " speed=" + String(speedPct));
}

// Called every loop: ramp-up and timeout.
void updateMotion() {
  if (!moving) return;
  unsigned long now = millis();
  if ((long)(now - moveEnd) >= 0) {
    stopAll();
    reply("DONE");
    return;
  }
  unsigned long t = now - moveStart;
  int duty = targetDuty();
  if (t < RAMP_MS) duty = (int)((long)duty * (40 + 60 * t / RAMP_MS) / 100);  // start at 40%, ramp to 100%
  setMotors(curL, curR, duty);

  if (moveCmd == 'F' && now - lastDistCheck > 60) {
    lastDistCheck = now;
    int d = readDistance();
    if (d > 0 && d < STOP_CM) { stopAll(); reply("STOP obstacle " + String(d) + "cm"); }
  }
}

// ---------------------------------------------------------------------
void doScan() {
  stopAll();
  const int angles[5] = {150, 120, 90, 60, 30};   // left .. right
  String out = "SCAN";
  for (int i = 0; i < 5; i++) {
    head.write(angles[i]);
    delay(250);
    int d = readDistance();
    out += " " + String(angles[i]) + ":" + String(d);
  }
  head.write(90);
  reply(out);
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
    case 'D': reply("DIST " + String(readDistance())); break;
    case 'C': doScan(); break;
    case '?':
      reply(String("STATUS v2 moving=") + (moving ? "1" : "0") +
            " speed=" + String(speedPct) + " dist=" + String(readDistance()));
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

// ---------------------------------------------------------------------
void setup() {
  pinMode(L_DIR, OUTPUT); pinMode(L_PWM, OUTPUT);
  pinMode(R_DIR, OUTPUT); pinMode(R_PWM, OUTPUT);
  pinMode(TRIG_PIN, OUTPUT); pinMode(ECHO_PIN, INPUT);
  stopAll();
  head.attach(HEAD_PIN);
  head.write(90);
  Serial.begin(9600);
  bt.begin(9600);
  reply("CLAUDEBOT v2 ready");
}

void loop() {
  readStream(Serial, usbBuf);
  readStream(bt, btBuf);
  updateMotion();
}
