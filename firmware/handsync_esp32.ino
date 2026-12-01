/*
 * HANDSYNC AI — ESP32 Bluetooth LE servo controller
 * Website compatibility: service FFE0, write characteristic FFE1.
 * Hardware: ESP32 + PCA9685 + 5 positional servos.
 * Arduino Library Manager: ArduinoJson, Adafruit PWM Servo Driver, Adafruit BusIO.
 * ESP32 BLE headers are included with the Espressif Arduino core.
 *
 * Safety: disconnect all servo horns during first tests; power servos from a
 * separate suitable supply; share GND between supply, PCA9685 and ESP32.
 * Calibrate each SERVO_MIN/MAX_DEG and pulse range for the actual mechanism.
 */
#include <Arduino.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <Wire.h>
#include <Adafruit_PWMServoDriver.h>
#include <ArduinoJson.h>

static const char *DEVICE_NAME = "HANDSYNC-ESP32";
static const char *SERVICE_UUID = "0000ffe0-0000-1000-8000-00805f9b34fb";
static const char *CHARACTERISTIC_UUID = "0000ffe1-0000-1000-8000-00805f9b34fb";
static constexpr uint16_t SERVO_HZ=50;
static constexpr uint32_t MIN_COMMAND_INTERVAL_MS=50; // cap at 20 Hz
static constexpr uint32_t SMOOTH_INTERVAL_MS=20;
static constexpr float MAX_STEP_DEG=3.0f;

enum Finger:uint8_t {THUMB,INDEX,MIDDLE,RING,PINKY,FINGER_COUNT};
const char *KEYS[FINGER_COUNT]={"thumb","index","middle","ring","pinky"};
const uint8_t CHANNEL[FINGER_COUNT]={0,1,2,3,4};
const float MIN_DEG[FINGER_COUNT]={10,10,10,10,10};
const float MAX_DEG[FINGER_COUNT]={165,165,165,165,165};
// Servo positions for an OPEN and CLOSED hand. Reverse a finger by swapping
// its two values here if its servo is mounted in the opposite direction.
const float OPEN_DEG[FINGER_COUNT]={10,10,10,10,10};
const float CLOSED_DEG[FINGER_COUNT]={165,165,165,165,165};
const uint16_t MIN_US[FINGER_COUNT]={500,500,500,500,500};
const uint16_t MAX_US[FINGER_COUNT]={2500,2500,2500,2500,2500};
Adafruit_PWMServoDriver pwm(0x40);
BLECharacteristic *controlCharacteristic=nullptr;
volatile bool clientConnected=false;
float currentDeg[FINGER_COUNT]={10,10,10,10,10};
float targetDeg[FINGER_COUNT]={10,10,10,10,10};
uint32_t lastCommand=0,lastSmooth=0;

uint16_t pulseTicks(uint16_t us){return (uint32_t(us)*SERVO_HZ*4096UL)/1000000UL;}
void writeAngle(uint8_t i,float deg){
  deg=constrain(deg,MIN_DEG[i],MAX_DEG[i]);
  float fraction=(deg-MIN_DEG[i])/(MAX_DEG[i]-MIN_DEG[i]);
  uint16_t pulse=MIN_US[i]+fraction*(MAX_US[i]-MIN_US[i]);
  pwm.setPWM(CHANNEL[i],0,pulseTicks(pulse));
}
void notifyStatus(const char *status){
  if(!controlCharacteristic||!clientConnected)return;
  JsonDocument d;d["status"]=status;JsonObject a=d["angles"].to<JsonObject>();
  for(uint8_t i=0;i<FINGER_COUNT;i++)a[KEYS[i]]=currentDeg[i];
  String out;serializeJson(d,out);controlCharacteristic->setValue(out.c_str());controlCharacteristic->notify();
}
void stopAndHold(){for(uint8_t i=0;i<FINGER_COUNT;i++){targetDeg[i]=currentDeg[i];writeAngle(i,currentDeg[i]);}Serial.println("STOP: holding current position");}

class ServerCallbacks:public BLEServerCallbacks{
 void onConnect(BLEServer*) override {clientConnected=true;Serial.println("BLE client connected");}
 void onDisconnect(BLEServer*) override {clientConnected=false;stopAndHold();BLEDevice::startAdvertising();Serial.println("BLE disconnected; advertising again");}
};
class CommandCallbacks:public BLECharacteristicCallbacks{
 void onWrite(BLECharacteristic *ch) override{
   String raw=ch->getValue();if(raw.length()==0||raw.length()>128)return;
   float input[FINGER_COUNT];
   if(raw.startsWith("{")){
     JsonDocument d;auto err=deserializeJson(d,raw.c_str());
     if(err){Serial.println("Rejected invalid JSON");return;}
     const char *cmd=d["command"]|"";
     if(strcmp(cmd,"STOP")==0){stopAndHold();notifyStatus("stopped");return;}
     for(uint8_t i=0;i<FINGER_COUNT;i++){
       if(!d[KEYS[i]].is<float>()&&!d[KEYS[i]].is<int>())return;
       input[i]=d[KEYS[i]].as<float>();
     }
   }else{
     // Compact BLE packet: thumb,index,middle,ring,pinky (<=19 bytes).
     char packet[129];raw.toCharArray(packet,sizeof(packet));char *saveptr=nullptr;
     for(uint8_t i=0;i<FINGER_COUNT;i++){
       char *part=strtok_r(i==0?packet:nullptr,",",&saveptr);if(!part)return;
       char *end=nullptr;long value=strtol(part,&end,10);
       if(end==part||*end!='\0')return;input[i]=static_cast<float>(value);
     }
     if(strtok_r(nullptr,",",&saveptr)!=nullptr)return;
   }
   if(millis()-lastCommand<MIN_COMMAND_INTERVAL_MS)return;
   float proposed[FINGER_COUNT];
   for(uint8_t i=0;i<FINGER_COUNT;i++){
     float v=input[i];
     if(!isfinite(v)||v<0||v>180)return;
     const float flex=constrain(v,0.0f,180.0f)/180.0f;
     proposed[i]=OPEN_DEG[i]+flex*(CLOSED_DEG[i]-OPEN_DEG[i]);
     proposed[i]=constrain(proposed[i],MIN_DEG[i],MAX_DEG[i]);
   }
   for(uint8_t i=0;i<FINGER_COUNT;i++)targetDeg[i]=proposed[i];
   Serial.printf("RX angle: %d,%d,%d,%d,%d\n",(int)input[0],(int)input[1],(int)input[2],(int)input[3],(int)input[4]);
   lastCommand=millis();notifyStatus("moving");
 }
};
void setup(){
 Serial.begin(115200);Wire.begin(21, 22); // ESP32 SDA=GPIO21, SCL=GPIO22
  pwm.begin();pwm.setPWMFreq(SERVO_HZ);delay(10);
 for(uint8_t i=0;i<FINGER_COUNT;i++)writeAngle(i,currentDeg[i]);
 BLEDevice::init(DEVICE_NAME);BLEDevice::setMTU(128);
 BLEServer *server=BLEDevice::createServer();server->setCallbacks(new ServerCallbacks());
 BLEService *service=server->createService(SERVICE_UUID);
 controlCharacteristic=service->createCharacteristic(CHARACTERISTIC_UUID,BLECharacteristic::PROPERTY_WRITE|BLECharacteristic::PROPERTY_WRITE_NR|BLECharacteristic::PROPERTY_NOTIFY);
 controlCharacteristic->addDescriptor(new BLE2902());controlCharacteristic->setCallbacks(new CommandCallbacks());
 service->start();BLEAdvertising *advertising=BLEDevice::getAdvertising();advertising->addServiceUUID(SERVICE_UUID);advertising->setScanResponse(true);BLEDevice::startAdvertising();
 Serial.println("HANDSYNC BLE ready; pair/connect using Connect Bluetooth in Chrome or Edge.");
}
void loop(){
 uint32_t now=millis();if(now-lastSmooth>=SMOOTH_INTERVAL_MS){lastSmooth=now;for(uint8_t i=0;i<FINGER_COUNT;i++){float delta=targetDeg[i]-currentDeg[i];if(fabs(delta)<0.5f)continue;currentDeg[i]+=constrain(delta,-MAX_STEP_DEG,MAX_STEP_DEG);writeAngle(i,currentDeg[i]);}}
 delay(2);
}
