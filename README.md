# Autonomous Multi-Game AI (`Ganshin-Ai`)

نموذج ذكاء اصطناعي مستقل ومتعدد الألعاب **مبني بأوزان جديدة مهيأة ومدرّبة من الصفر** لنظام Android، مع تطبيق Android يستضيفه بالكامل.

> **التزام بالشفافية والملكية:** لا يعتمد هذا المشروع على `Qwen3-VL` كنواة أساسية، ولا يُدّعى فيه أن حفظ الخبرات يساوي تدريباً فعلياً للأوزان. كل وحدة مفصولة ومختبرة ومدقَّقة بسجلات تشغيل حقيقية.

## البنية المعمارية للمستودع

| الوحدة | الوصف |
|---|---|
| `ai-core/` | شبكة عصبية مخصصة بالكامل من الصفر بـ Kotlin (`Conv2d 3x3` + `SiLU` + `AvgPool 2x2` + `Linear` + `LayerNorm` + `GRUCell` + `Actor` منفصل ومستمر + `Critic` + رأس فضول داخلي `Forward Dynamics`) مع **Backpropagation/BPTT دقيق** ومُحسّن **Adam**، تسلسل ثنائي `AIMA` محمي بـ **CRC32**، وحارس Singleton `ModelEngineRegistry` لمنع التحميل المزدوج (بما في ذلك أي محوّل اختياري لـ `Qwen3-VL`). |
| `game-core/` | `SceneAnalyzer` (تحويل إطارات ARGB إلى موتر 6 قنوات + كشف أزرار التحكم والعناصر وشريط الصحة وقياس تغيّر المشهد بعد الفعل)، `GamePluginRegistry` (يدعم Genshin Impact والألعاب الجديدة التكيفية دون تعديل النواة)، 3 محاكيات ألعاب مختلفة (`OpenWorldArenaSim`, `PlatformPuzzleSim`, `TacticalArenaSim`)، و`GameModSandbox` الآمن (يسمح بالتعديل **فقط** داخل الألعاب التجريبية/المملوكة ويرفض الألعاب المحمية). |
| `evolution-core/` | `ExperienceMemoryStore` (ذاكرة طويلة الأمد معزولة لكل لعبة + مهارات عامة مشتركة + سجل تدقيق يفصل `EXPERIENCE_STORAGE` عن `POLICY_ADAPTATION` و`WEIGHT_TRAINING`)، `AutonomousEvolutionSystem` (تقييم دوري، كشف نقاط الضعف، استنساخ وطفرات في بيئة معزولة، مقارنة الأساس بالمرشح، ترقية الأفضل أو **تراجع تلقائي**، حفظ نسخ إصدارية للأوزان)، و`TrainingRunnerMain` الذي يدرّب النموذج من الصفر ويُصدّر `amgai_v1_base.bin`. |
| `dev-engine/` | `AutonomousDevEngine` (دعم `Kotlin`، `Java`، `JavaScript`، `Python`، فاحص أمني، نسخ احتياطية قبل التعديل، توليد اختبارات، وتوليد مشاريع Android كاملة مع SQLite وواجهات عربية)، و`LocalApkBuilder` (فحص أدوات البناء، بناء مستقل عبر `aapt2`/`javac`/`d8`/`zipalign`/`apksigner` أو Gradle، تحليل السجلات والإصلاح التلقائي، **والتحقق الصارم من سلامة ملف APK قبل إعلان النجاح**). |
| `app/` | تطبيق Android بواجهة عربية Material 3 RTL: لوحة اللعب والاستكشاف المباشرة (`ArenaView`)، أيقونة الروبوت العائمة (`RobotOverlayService`)، خدمة الوصول (`GameAccessibilityService`)، التقاط الشاشة (`ScreenCaptureService`)، الصوت والمحادثة (`VoiceCommandManager`)، الفاحص الداخلي والإصلاح الآمن (`DiagnosticsEngine`)، وتثبيت APK بموافقة المستخدم عبر `FileProvider` الرسمي. الأوزان الأساسية مضمّنة داخل `app/src/main/assets/models/amgai_v1_base.bin`. |

## التقارير المثبتة بعد التحقق

- `docs/reports/training_report.md` — نتائج التدريب الفعلي للأوزان من الصفر، التطور التلقائي، ونقل المهارات.
- `docs/reports/apk_build_report.md` — نتيجة توليد تطبيق Android تجريبي وبنائه إلى ملف APK موثّق.
- `docs/ON_DEVICE_TOOLCHAIN.md` — شرح واقعي لمتطلبات بناء APK مباشرةً على الهاتف بدون حاسوب وبدون Termux.

## التشغيل والبناء

```bash
# 1) تشغيل جميع اختبارات الوحدات (تشمل التحقق التفاضلي من المشتقات Analytical vs Finite-Difference)
gradle :ai-core:test :game-core:test :evolution-core:test :dev-engine:test --no-daemon

# 2) تدريب النموذج من الصفر وتصدير الأوزان المدمجة + التقرير
gradle :evolution-core:run --args="$(pwd)" --no-daemon

# 3) توليد مشروع Android تجريبي وبنائه والتحقق من ملف APK
gradle :dev-engine:run --args="$(pwd)" --no-daemon

# 4) بناء التطبيق الرئيسي AMGAI Android APK
gradle :app:assembleDebug --no-daemon
```

## قيود الأمان والشفافية

- لا تعديل على ملفات نظام Android ولا تجاوز لصلاحيات النظام.
- لا تثبيت صامت للتطبيقات (يُستخدم مثبّت Android الرسمي بموافقة المستخدم فقط).
- لا تعديل على خوادم أو حسابات الألعاب الخارجية المحمية (مثل Genshin Impact).
- وحدة `GameModSandbox` تعمل حصراً على الألعاب التجريبية/المملوكة للمشروع.
