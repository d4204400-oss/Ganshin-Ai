# توثيق بيئة البناء المحلية على الهاتف (On-Device APK Toolchain)

## بيئة الاستخدام المستهدفة
- نظام التشغيل: **Android فقط** (بدون حاسوب خارجي وبدون Termux).
- الذاكرة العشوائية: **12GB RAM**.
- التخزين: **256GB**.
- الاتصال: **Wi-Fi**.

## كيف يعمل `LocalApkBuilder` فعلياً على Android؟

يدعم `LocalApkBuilder` داخل تطبيق AMGAI ثلاثة أوضاع تنفيذ مرتّبة حسب الأفضلية:

1. **المسار المستقل الخفيف (`STANDALONE_AAPT2_JAVAC_D8`) — الأنسب للهاتف:**
   - خط الأنابيب: `aapt2 compile` ← `aapt2 link` ← `javac` (أو `ToolProvider` داخل الـ JVM عند توفره) ← `d8` (تنفيذ مباشر أو `d8.jar` عبر `java -cp`) ← `zipalign` ← `apksigner` (تنفيذ مباشر أو `apksigner.jar` عبر `java -jar`) ← `apksigner verify`.
   - يدعم `LocalApkBuilder` الآن البحث في جميع المسارات المتوافقة مع Android 10+:
     - `context.applicationInfo.nativeLibraryDir` (للملفات التنفيذية المجمّعة كمكتبات `libaapt2.so`, `libd8.so`, `libzipalign.so`, `libapksigner.so`, `libjavac.so`, `libjava.so`, `libkeytool.so`).
     - `context.filesDir/toolchain/` ومجلداته الفرعية (`bin/`, `build-tools/`, `jdk/bin/`, `lib/`).
     - `ANDROID_HOME` / `ANDROID_SDK_ROOT` / `/opt/android-sdk` (لبيئات البناء على Linux).
   - كما يفحص `LocalApkBuilder` قابلية التنفيذ الفعلية (اختبار سياسة **W^X**)، ومعمارية الجهاز (`os.arch`)، وحالة التوقيع (`apksigner verify`) بصدق دون ادعاء نجاح ملف غير موقّع.

2. **دعم حزم JAR داخل الـ JVM (تجاوز الاعتماد على `/bin/sh`):**
   - في Android لا توجد سكربتات غلاف تقليدية مثل `/bin/sh` لتشغيل `d8` أو `apksigner`. لذلك يبحث `LocalApkBuilder` أيضاً عن `d8.jar` و`apksigner.jar` ويُشغّلهما عبر `java` مباشرة عند توفر JVM، أو يستدعي `javax.tools.ToolProvider.getSystemJavaCompiler()` داخل نفس العملية إن كان متاحاً.

3. **مسار Gradle (`GRADLE_ASSEMBLE_DEBUG`):**
   - يُستخدم تلقائياً كخيار احتياطي في بيئات التطوير التي توفر `gradle` + `java` + `android.jar`.

## الحقيقة التقنية لعدم تضمين OpenJDK/Android SDK الكاملة داخل ملف APK الرئيسي

- حجم OpenJDK + `android.jar` + `aapt2` + `d8` المترجمة لمعمارية `arm64-v8a` يتجاوز **250–600MB**.
- ابتداءً من **Android 10+**، تفرض سياسة **W^X (Write XOR Execute)** منع تنفيذ أي ثنائيات يتم تنزيلها أو نسخها إلى مجلد `filesDir/` القابل للكتابة؛ لذلك يجب أن تكون الثنائيات التنفيذية لـ ARM64 إما:
  - مضمّنة داخل `lib/arm64-v8a/` (`nativeLibraryDir`) في **حزمة بناء/إضافة مستقلة** مع `android:extractNativeLibs="true"`، **أو**
  - منفَّذة عبر محرك JVM/JAR داخلي لا ينشئ ثنائيات أصلية في `filesDir/` (مثل `ecj.jar` + `d8.jar` + `apksigner.jar` مع أداة `aapt2` بصيغة `libaapt2.so`)، **أو**
  - مُرسَلة عبر Wi-Fi إلى خادم بناء/GitHub Actions وإرجاع ملف APK الموقّع للتثبيت الرسمي.

## ما تحقّقنا منه وما يتطلب حزمة ARM64 خارجية

- **مُتحقّق فعلياً داخل المشروع:**
  - توليد مشروع Android متكامل (`MainActivity`, `NotesDbHelper`, `AndroidManifest.xml`, `res/`, اختبارات JUnit، وملفات Gradle) محلياً على الهاتف.
  - الفحص الأمني والتركيبي للكود قبل الحفظ مع نسخ احتياطية تلقائية.
  - بناء المشروع المولّد فعلياً إلى APK موقّع عبر `STANDALONE_AAPT2_JAVAC_D8` في بيئة التحقق Linux SDK، مع التحقق من `PK` magic و`AndroidManifest.xml` و`classes.dex` والتوقيع (`apksigner verify`).
  - فحص صادق لمكونات الهاتف (`deviceArch`, `nativeLibraryDir`, `wxExecutable`, `jarsFound`, `missingItems`, `isSigned`).
- **ما يتطلب حزمة ARM64 فعلية لتشغيل البناء 100% بلا اتصال على هاتف Android:**
  - ملفات `arm64-v8a`: `libaapt2.so`، `libzipalign.so`، `android.jar` (API 34+)، ومترجم Java/DEX (`ecj.jar` أو OpenJDK ARM64 مع `d8.jar` و`apksigner.jar`).
  - عند توفير هذه الحزمة ضمن `nativeLibraryDir` + `filesDir/toolchain/`، يعمل خط الأنابيب المحلي بالكامل بدون حاسوب وبدون Termux، ثم يفتح مثبّت Android الرسمي بموافقة المستخدم.
