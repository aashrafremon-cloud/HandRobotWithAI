# HANDSYNC AI — Android Native

تطبيق Kotlin أصلي يستخدم CameraX وMediaPipe Hand Landmarker لمعالجة اليد محليًا، ويتصل بيد ESP32 عبر BLE. UUIDs ورسائل المحركات مطابقة لـ`firmware/handsync_esp32.ino` في جذر المستودع.

## إعداد Android Studio

1. ثبّت Android Studio وAndroid SDK Platform 35.
2. نموذج MediaPipe `hand_landmarker.task` مضمن في `app/src/main/assets/`.
3. افتح مجلد `android-native` في Android Studio وانتظر Gradle Sync.
4. صِل هاتف Android حقيقيًا عبر USB مع تفعيل Developer options وUSB debugging.
5. شغّل التطبيق وامنح صلاحيات Camera وNearby devices.
6. اتصل بـ`HANDSYNC-ESP32`، ثم ابدأ الكاميرا. زر تسليح المحركات لا يعمل إلا بعد اتصال BLE ورؤية اليد.

## بناء APK للاختبار

```bash
cd android-native
./gradlew assembleDebug
```

ينتج APK الاختبار في `app/build/outputs/apk/debug/app-debug.apk`. يتطلب البناء Android SDK وJDK مثبتين. استخدم **Build > Build APK(s)** من Android Studio إذا لم يكن SDK متاحًا في سطر الأوامر.

## بروتوكول BLE

- الخدمة: `0000ffe0-0000-1000-8000-00805f9b34fb`
- خاصية الكتابة: `0000ffe1-0000-1000-8000-00805f9b34fb`
- حزمة الحركة: `thumb,index,middle,ring,pinky`، مثال `0,35,90,120,45`
- الإيقاف: `{"command":"STOP"}`

## السلامة

الإخراج الفعلي يبدأ غير مسلّح. فقدان اليد يرسل STOP ويفصل التسليح. لاختبار أول مرة، افصل أذرع السيرفو عن الأصابع، وعاير حدود السيرفو والطاقة قبل توصيلها بالميكانيكا.
