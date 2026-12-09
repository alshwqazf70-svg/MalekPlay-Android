# تقرير: إصلاح «الفيديو التالي»، استعادة فشل GPU، وتحسين الشاشة الرئيسية

الفرع: `arena/b1fc4fe7-malekplay-android`

---

## 1) خطأ «الانتقال إلى الفيديو التالي»

### السبب الجذري (مؤكد من كود Media3 نفسه)

كانت الشاشة تنادي `MediaController.seekToNext()` و`MediaController.seekToPrevious()` مباشرةً. وهذا خطأ بثلاث طبقات:

| # | المشكلة | الدليل |
|---|---------|--------|
| 1 | **`seekToPrevious()` لا تعني «الفيديو السابق»**. عند تجاوز الموضع 3 ثوانٍ (وهو الحال دائماً تقريباً)، تُعيد Media3 تشغيل **الفيديو نفسه من البداية** بدل الانتقال للحلقة السابقة. | `BasePlayer.seekToPrevious()` و`MediaControllerImplBase.seekToPrevious()`: `else { seekToInternal(getCurrentMediaItemIndex(), 0) }` |
| 2 | **`seekToNext()` لا تفعل شيئاً صامتاً** في آخر القائمة، وكذلك عند تفعيل `REPEAT_MODE_ONE` (لأن Media3 تحوّل وضع ONE إلى OFF لحساب التنقل). الزر كان يبقى مفعّلاً بلا أي نتيجة ولا تفسير. | `BasePlayer.seekToNext()` → `ignoreSeek(...)`، و`getRepeatModeForNavigation()` |
| 3 | **حالة الزر كانت محسوبة من قائمة مختلفة عن القائمة التي يملكها المشغل**: `hasNext = currentIndex < queue.lastIndex`، و`queue` (قائمة النطاق) تبقى فارغة في التشغيل المفرد/البث وتتأخر عن الانتقالات، بينما المشغل يملك عدة عناصر فعلياً. | `VideoPlayerScreen.kt` + `_queue` في `PlayerViewModel` |

النتيجة على الجهاز: زر «التالي» يظهر مفعّلاً ثم لا يفعل شيئاً، وزر «السابق» يعيد نفس الحلقة من البداية.

### الإصلاح

- ملف جديد `PlayerQueueNavigationPolicy.kt`: قرار خالص ومُختبَر يفرّق بين خمس حالات (`MOVE`, `UNAVAILABLE_EMPTY`, `UNAVAILABLE_NO_NEXT`, `UNAVAILABLE_NO_PREVIOUS`, `UNAVAILABLE_COMMAND`).
- `PlayerViewModel.seekToNext/seekToPrevious` صارا يستخدمان `seekToNextMediaItem()` / `seekToPreviousMediaItem()` (انتقال حقيقي بين عناصر القائمة) مع فحص `isCommandAvailable` و`mediaItemCount`.
- حالة الزرين تُقرأ الآن من **المشغل الحيّ** عبر `canSeekToNextItem` / `canSeekToPreviousItem`، وتتحدّث عند: الاتصال، `onTimelineChanged`، وكل `onMediaItemTransition`. لم تبقَ أي مقارنة بـ`queue.lastIndex` في مشغّل الفيديو ولا الصوت.
- **لا مزيد من الصمت**: كل طلب مرفوض يعرض رسالة عربية واضحة («هذا آخر فيديو في القائمة…»، «هذا أول فيديو في القائمة…»، «المشغل غير جاهز…»).
- عنوان الحلقة والترجمة والإشارات المرجعية صارت تُشتق من **العنصر الذي يشغّله المشغل فعلاً** (`currentItemId`) لا من معرّف التنقل الثابت، فلا تصف الشاشة حلقة بينما تُشغّل أخرى.
- أوامر التحكم عن بُعد (WebCast) انتقلت أيضاً إلى نفس المسار بدل النداء الخام.

---

## 2) فشل GPU بلا استعادة آمنة

### السبب الجذري

كان `PlaybackService` عند `ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED` (7000) أو `..._PROCESSING_FAILED` (7001) **يسجّل الرقم القياسي فقط** ثم يتوقف. وMedia3 تحوّل خطأ `VideoSink` إلى خطأ مشغّل دائم في الـrenderer، فتتجمد الصورة حتى يخرج المستخدم — مع أن مسار السطح العتادي سليم تماماً، والمكسور فقط هو سلسلة الشيدر الاختيارية.

### الإصلاح

- ملف جديد `GpuFailureRecoveryPolicy.kt`: يحكم **متى** يجوز الاستعادة (خطأ GPU + السلسلة مثبّتة فعلاً + لم تُجرَّب لهذا العنصر من قبل) و**من أين** يُستأنف التشغيل (تراجع 750ms، محصور بين 0 والمدة).
- `PlaybackService`:
  - يفصل السلسلة (`disableAllVideoEnhancements()` + `applyEffectChain(emptyList(), allowRebind = false)`) — إعادة `prepare()` دون فصل السلسلة تُكرّر الفشل نفسه.
  - يُعيد `prepare()` ويقفز إلى الموضع المحفوظ ويُعيد حالة التشغيل.
  - **حرس ضد حلقات إعادة المحاولة**: محاولة واحدة لكل عنصر (`gpuRecoveryRetriedMediaId`)، وتُصفَّر عند الانتقال لعنصر جديد، وتُلغى في `onDestroy`.
  - كل خطوة داخل `runCatching`: أي استثناء هنا كان سيحوّل خطأً قابلاً للاستعادة إلى انهيار.
  - حالة الاستعادة تُنشر عبر `SessionResult` (`KEY_STATE_GPU_RECOVERY_COUNT` + الرسالة)، فيُظهر المشغّل توستاً عربياً مرة واحدة بدل الصورة المجمّدة.

---

## 3) الشاشة الرئيسية

### العيوب التي وُجدت وأُصلحت

| # | العيب | الأثر | الإصلاح |
|---|-------|-------|---------|
| 1 | `ActionRail` تستخدم `key = { it.title }` | مفتاحان متطابقان في شريط المشاركة (الكمبيوتر والبث كلاهما بنفس الوجهة) → كسر هوية عناصر LazyRow | `itemsIndexed` بمفتاح `index+title` |
| 2 | `AnimatedVisibility(visible = true)` | الانتقال لا يعمل أبداً؛ مجرد غلاف recomposition بلا فائدة | `MutableTransitionState` يُنتج دخول الهيرو مرة واحدة فعلاً |
| 3 | الهيرو يأخذ `continueWatching.firstOrNull()` دون فحص | فيديو شبه منتهٍ يقبع في الهيرو بشريط تقدّم ممتلئ | سياسة `heroItem` تطلب `isInProgress` |
| 4 | «أضيفت حديثاً» تكرّر بوستر الهيرو | نفس الفيلم مرتين على شاشة الهاتف | استبعاد معرّف الهيرو من الشريط |
| 5 | حالة الفراغ تقارن `videos` مع `allMedia` (تدفّقان مستقلان) | وميض «مكتبتك فارغة» فوق مكتبة مليئة أثناء بدء التشغيل البارد | مقارنة من نفس اللقطة + مهلة استقرار 700ms |
| 6 | الشاشة تجمع `allMedia` كاملاً لسؤال واحد: «هل المكتبة فارغة؟» | تحميل كل صفوف الفهرس وإعادة تركيبها عند أي تغيير | الاعتماد على `stats.videoCount/audioCount` |
| 7 | `remember(...)` مبنية على لامبدا التنقل | اللامبدا تُعاد في كل recomposition → إعادة بناء القوائم وتوصيل مستمعين | `rememberUpdatedState` + مفاتيح على البيانات |
| 8 | تدرّجات الهالة تُبنى في كل إطار تمرير | تخصيصات بلا داعٍ أثناء السكرول | `remember` للفرشات |
| 9 | رسائل الفراغ غير موسّطة داخل عمود موسّط | نص ملتصق باليمين في واجهة RTL | `textAlign = Center` |
| 10 | `queue.lastIndex` كمصدر لحالة الانتقال | نفس عيب القسم الأول | حُذف |

كل قرارات الأرفف صارت في `HomeShelfPolicy` (خالص + 13 اختباراً) بدل أربعة استدعاءات `firstOrNull/take` متفرقة قد تتناقض.

---

## ملفات

**جديدة:** `player/PlayerQueueNavigationPolicy.kt`، `player/GpuFailureRecoveryPolicy.kt`، `ui/home/HomeShelfPolicy.kt`، `PlayerQueueNavigationPolicyTest.kt` (7)، `GpuFailureRecoveryPolicyTest.kt` (7)، `HomeShelfPolicyTest.kt` (13).

**معدّلة:** `PlaybackService.kt`، `PlaybackVideoEffects.kt`، `PlayerViewModel.kt`، `VideoPlayerScreen.kt`، `AudioPlayerScreen.kt`، `HomeScreen.kt`، `.github/workflows/android.yml`.

## أخطاء ارتكبتُها أثناء التنفيذ (وأُصلحت)

1. استوردتُ `MutableTransitionState` من `androidx.compose.animation` لكنه في `androidx.compose.animation.core` → فشل `compileDebugKotlin` في CI. أُصلح في `eaa0395`.
2. كتبتُ `HomeShelfPolicyTest` كاختبار JUnit عادي مع `Uri.parse` (واجهة أندرويد) → لزم `@RunWith(RobolectricTestRunner::class)` كما في بقية اختبارات السياسات.
3. `assHandler` في `PlaybackService` مكتوب لكنه غير مقروء في أي مكان — لم أُغيّره لأنه خارج نطاق المهمة، وأذكره هنا للشفافية.
4. ظنّت أول مرة أن سبب «التالي» هو `REPEAT_MODE_ONE` وحده؛ القراءة الفعلية لكود Media3 أثبتت أن `seekToPrevious` (إعادة التشغيل من 0) جزء من العيب نفسه.
