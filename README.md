# ProxyBrowser — SANTO0TA/app (v3 Full Bundle)

متصفح أندرويد متكامل (`com.example.proxybrowser`) جاهز للبناء التلقائي عبر GitHub Actions (`JDK 17` / `Android SDK 34` / `Gradle 8.7` / `AGP 8.5.2` / `Kotlin 1.9.24`).

## المميزات المدمجة بالكامل
- **LocalAuthProxy.kt (مستقل ومنفصل):** وسيط محلي على `127.0.0.1` لإدارة بروكسيات HTTP/HTTPS Authenticated (مثل Webshare) بصيغ `ip:port:user:pass` و`http://user:pass@ip:port` مع فحص IP خارجي مباشر عبر `ipv4.webshare.io`.
- **6 أزرار علوية مخصصة:** المربع (إدارة الجلسات)، فيسبوك (الصفحة الافتراضية)، الحساب (التقاط وحفظ الحساب في الخزنة)، الدرع (البروكسي)، الكوكيز (نسخ/عرض/حقن)، سلة المهملات (تنظيف الجلسة/فتح سلة الخزنة).
- **زر `SEVEN | FAST ACCOUNT`:** قائمة وصول سريع لكل مهام الحسابات والجلسات وفحص البروكسي.
- **أيقونة فيسبوك عائمة قابلة للسحب (Draggable FAB).**
- **الخزنة (VaultActivity):**
  - حفظ محلي غير مشفر (JSON داخل مساحة التطبيق فقط لسهولة الوصول والنسخ الاحتياطي، ولا يتم إرسال أي بيانات لأي سيرفر خارجي).
  - سلة مهملات آمنة (استعادة / حذف نهائي / إفراغ السلة مع نسخة احتياطية).
  - مولّد كود **2FA TOTP** حيّ يتحدث كل ثانية (RFC 6238، بدون مكتبات خارجية).
  - محلل لصق سريع (`uid|pass|2fa|email|cookies`) وتنبيه عند تكرار `c_user` UID.
  - تصدير متعدد الصيغ: **TXT** (بقوالب جاهزة ومخصصة) + **CSV** (UTF-8 BOM للعربية) + **Excel (.xlsx)** أصلي بدون Apache POI عبر `SimpleXlsxExporter.kt`.
- **إصلاحات البناء والاستقرار:**
  - استخدام `uiExecutor` بدل `mainExecutor` لتفادي تعارض `getMainExecutor()`.
  - استخدام `android.util.Base64` وتجنب APIs الخاصة بـ Android 8+ لضمان التوافق الكامل مع `minSdk 24`.
  - أيقونات Launcher متكاملة وملف `provider_paths.xml` للمشاركة المباشرة.

## تقدير خاص
أفكار الحفظ التلقائي والتقاط بيانات الدخول وتعدد قوالب التنسيق في الخزنة مستوحاة بتقدير من **فارس**.

## طريقة التثبيت عبر Termux
```bash
cd ~/app
git checkout -B main
unzip -o ~/storage/downloads/ProxyBrowser-SANTO0TA-v3.zip -d .
git add -A
git commit -m "ProxyBrowser v3: full bundle with Vault, 2FA, XLSX export, 6 icons & SEVEN bar"
git push origin main
```
