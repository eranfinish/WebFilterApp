# ספייק A0.27: ווטו של ההורה אצל ילד מגיל 13, כשה-DNS מוצפן

**שאלה:** כשה-DNS של הילד יוצא מוצפן (DNS פרטי במצב strict, A0.26), האם אפשר בכל זאת לחסום אתרים שההורה בחר, כך שאתר נפתח רק אם **גם** הסינון המשפחתי **וגם** הכללים שלנו מאשרים? השיטה שנבחרה (ANDROID-PLAN, 2026-11-29): קריאת SNI ו-`Host` ב-forwarder, ו-Chrome מנוהל מה-PO שלנו.

**תשובה קצרה:** **כן, על אמולטור API 37.**
- ה-forwarder חוסם לפי SNI (דומיין ותת-דומיין) ולפי `Host` בפורט 80. השכבה הזו רואה את כל האפליקציות, גם כשה-DNS מוצפן.
- התנאי לכך: לאסוף את כל ה-ClientHello לפני ההחלטה.
  - בכל חיבורי ה-TLS של user 10 בזמן תאי Chrome (רובם של Chrome ושל Google), 54 ה-ClientHello היו בגודל 1534–1827 בתים ונשלחו **בשתי חבילות**.
  - בריצות שלא נשמרו נראו גם ClientHello של 2.2–2.3 KB.
  - הבדיקה הקודמת קראה רק את החבילה הראשונה, ולכן בחלק מהמקרים הייתה מפספסת את השם ומתירה את החיבור.
- Chrome קיבל מה-PO שלנו את `URLBlocklist`, את `DnsOverHttpsMode=off` ואת `EncryptedClientHelloEnabled`.
  - ב-`chrome://policy` שלושתם מופיעים עם המקור Platform, הרמה Mandatory, והערך שנשלח, בלי שגיאה.
  - אתר חסום מציג דף "Your organization doesn't allow".
- QUIC (UDP 443) נדחה, ו-Chrome חזר ל-TCP בלי בעיה נראית לעין.
- ECH לא הופיע. כשמדיניות ה-ECH בברירת המחדל ו-`crypto.cloudflare.com` לא חסום, דף הבדיקה שלו הראה `sni=plaintext`.
- כשחיבור בלי שם נחסם (`noName=block`), Chrome המשיך לעבוד, ובמשך כ-70 שניות לא נחסם אף חיבור שלו.
- ההורה (user 0) לא הושפע.

הכול רץ על **AOSP emulator, Android 17 (API 37), `Medium_Phone_API_37.0`, Chrome 145.0.7632.218, בלי חשבון Google ובלי Family Link**. לא נבדק על מכשיר אמיתי. כל מספר כאן מגובה בקובץ תחת [evidence/](evidence/).

---

## 1. סביבה ושיטה

| פריט | ערך |
|---|---|
| מכשיר | `emulator-5580`, אותו AVD ואותו DO כמו A0.26. הילד הוא user 10 ("A026 child"), וה-DPC הוא ה-PO שלו, עם Always-on VPN במצב lockdown |
| DNS | DNS פרטי strict (`family.cloudflare-dns.com`) מה-DO. 853 עובר בטאנל, ו-`addDnsServer` פעיל (כללי המוצר מ-A0.26) |
| Forwarder | הקוד של A0.26, עם `FlowInspector` חדש ([Inspect.kt](kotlin/app/src/main/java/com/webfilter/spike/a026/net/Inspect.kt)). הוא מחזיק את הבתים של הלקוח עד שנאסף כל רשומת ה-TLS (443, עד 16389 בתים) או כל כותרות ה-HTTP (80, עד 8192 בתים), ורק אז מחליט: RST ללקוח, או העברת כל הבתים לשרת. רשימת החסימה ומדיניות "אין שם" נקראות מ-`tunnel.cfg` |
| מדיניות "אין שם" | `noName=allow` מתיר, ו-`noName=block` חוסם, חיבור 443 או 80 שאין בו שם קריא: TLS בלי SNI, תוכן שאינו TLS, רשומה גדולה מדי, HTTP בלי `Host`, או FIN לפני שהגיע שם |
| Chrome | `chrome_enable` (`enableSystemApp`) ו-`chrome_set` (`setApplicationRestrictions`) מה-PO ב-user 10 ([CmdReceiver.kt](kotlin/app/src/main/java/com/webfilter/spike/a026/CmdReceiver.kt)). את מסך הפתיחה והתנאים של Chrome ("Stay signed out") ההורה אישר בעצמו |
| דגימות | 6 ClientHello אמיתיים מ-Edge במחשב הפיתוח ([tools/capture-hello.mjs](tools/capture-hello.mjs)), תחת [test/resources/hello](kotlin/app/src/test/resources/hello/): 1740–1772 בתים, סדר הרחבות אקראי. ה-SNI נמצא בהיסטים 169 עד 1662, ובשלוש דגימות הוא אחרי בית 1360 |
| בנייה | Gradle עדיין נכשל על המארח, ולכן הבנייה נעשתה עם [scripts/build27.sh](scripts/build27.sh). בדיקות יחידה: **50/50** ([evidence/build-manual-1.log](evidence/build-manual-1.log)), כולל [VetoTest.kt](kotlin/app/src/test/kotlin/com/webfilter/spike/a026/VetoTest.kt) (10) ושתי בדיקות forwarder עם ClientHello מפוצל |

שני סוגי בדיקה:
- **תאי טאנל:** [scripts/run27.sh](scripts/run27.sh) עם probe באפליקציה רגילה (OkHttp/HttpURLConnection). כל תא מתחיל בשער: ההורה פותר את `example.org` ומקבל `0.0.0.0` על `malware.testcategory.com`. רשימת החסימה היא `wikipedia.org,veto-test.example`.
- **תאי Chrome:** [scripts/chrome27.sh](scripts/chrome27.sh). כל תא פותח URL ב-Chrome של הילד, שומר צילום מסך ולוג של ה-forwarder. רשימת החסימה של ה-forwarder היא `wikipedia.org,crypto.cloudflare.com` ([evidence/chrome/01-setup.txt](evidence/chrome/01-setup.txt)), ו-`URLBlocklist` הוא `example.com`.

---

## 2. תאי הטאנל (probe באפליקציה רגילה)

כל שלושת התאים עברו את השער. התוצאות של הילד נמצאות ב-`07-child-probe-results.txt`, החלטות ה-forwarder ב-`08b-veto-lines.txt`, ובדיקת ההורה ב-`09-parent-probe-results.txt`.

| בדיקה (ילד) | V0: ווטו כבוי | V1: ווטו פעיל, אין שם → מתיר | V2: ווטו פעיל, אין שם → חוסם |
|---|---|---|---|
| `https://en.wikipedia.org/` | 200 | **נחסם** (RST על IPv4, ואז IPv6 נדחה) | **נחסם** |
| `https://en.m.wikipedia.org/` (תת-דומיין) | 200 | **נחסם** | **נחסם** |
| `https://example.org/` | 200 | 200 | 200 |
| `http://en.wikipedia.org/` (פורט 80) | 301 | **Connection reset** (`http_rst`) | **Connection reset** |
| `http://example.org/` | 200 | 200 | 200 |
| TLS ל-`1.1.1.1` לפי IP, בלי שם (DoH) | עבר, וקיבל תשובת DNS | **עבר, וקיבל תשובת DNS** | **נחסם** (reset ב-TLS) |
| UDP ל-`1.1.1.1:443` (נתיב QUIC) | אין תשובה תוך 3 שניות | אין תשובה | אין תשובה |
| פתרון `malware.testcategory.com` | FAIL תוך 3 ms (ראו §6) | `0.0.0.0` | `0.0.0.0` |
| **הורה:** `https://en.wikipedia.org/` / `malware…` | 200 / `0.0.0.0` | 200 / `0.0.0.0` | 200 / `0.0.0.0` |

מה זה אומר:
- **AND עובד:** גם כשהווטו פעיל, הדומיין שהסינון המשפחתי חוסם עדיין מחזיר `0.0.0.0`, והשכבה שלנו רק מוסיפה חסימות.
- **פרצה כש"אין שם" מותר:** אפליקציה שמדברת DoH ישירות עם `1.1.1.1` לפי IP מקבלת DNS שלא עובר דרך הסינון המשפחתי. בתא V1 זה עבד. `noName=block` סוגר את זה (V2). DoH לשרת **עם** שם, כמו `cloudflare-dns.com` או `dns.google`, נחסם רק אם השם ברשימה, ולכן רשימת המוצר צריכה לכלול ספקי DoH ידועים (§5).
- ה-ICMP שה-forwarder שולח על UDP 443 לא מגיע לאפליקציה כשגיאה. היא פשוט מחכה עד ה-timeout. Chrome לא נפגע מזה (§3).

---

## 3. תאי Chrome (user 10, Chrome 145)

| תא | URL | תוצאה ב-Chrome | ה-forwarder |
|---|---|---|---|
| C0 | `chrome://policy` | `DnsOverHttpsMode`, `EncryptedClientHelloEnabled` ו-`URLBlocklist` עם המקור **Platform** ([C0-chrome-policy.png](evidence/chrome/C0-chrome-policy.png)). בפרטים: `off` ו-`false`, החלה על Device, ברמה **Mandatory**, בלי שורת שגיאה ([status](evidence/chrome/C0-chrome-policy-status.png), [ech](evidence/chrome/C0-chrome-policy-status-ech.png)) | — |
| C1 | `https://example.com/` (ב-`URLBlocklist`) | **"example.com is blocked. Your organization doesn't allow you to view this site"** ([C1](evidence/chrome/C1-example-com.png)) | ראה חיבור TLS ל-`example.com` ו**התיר** אותו (`verdict=allow`), כנראה חיבור מוקדם של Chrome. הדף נחסם בכל זאת |
| C2 | `https://example.org/` | נטען ([C2](evidence/chrome/C2-example-org.png)) | `verdict=allow` |
| C3 | `https://en.wikipedia.org/` (ברשימת ה-forwarder בלבד) | **ERR_CONNECTION_RESET**, דף שגיאה רגיל ולא דף חסימה ([C3](evidence/chrome/C3-wikipedia.png)) | `name=en.wikipedia.org … segs=2 verdict=block` |
| C4 | `https://www.cloudflare.com/cdn-cgi/trace` (ECH בברירת המחדל) | נטען: **`sni=plaintext`**, `http=http/2`, `kex=X25519MLKEM768` ([C4](evidence/chrome/C4-ech-control.png); שורת ה-IP הציבורי הושחרה) | `name=www.cloudflare.com verdict=allow` |
| C5 | `https://crypto.cloudflare.com/cdn-cgi/trace` (ECH בברירת המחדל, השם ברשימת ה-forwarder) | **נחסם** (reset) | 12 שורות `name=crypto.cloudflare.com verdict=block`. השם האמיתי נשלח בגלוי |
| C6 | אותו URL, אחרי `EncryptedClientHelloEnabled=false` ([C6-chrome-set.txt](evidence/chrome/C6-chrome-set.txt)) | **נחסם** | `verdict=block` |
| C7 | `noName=block`, `block=wikipedia.org` (בלי crypto), ECH בברירת המחדל ([C7-setup.txt](evidence/chrome/C7-setup.txt)). נטענו `crypto.cloudflare.com/cdn-cgi/trace`, `example.org` ו-`www.cloudflare.com/cdn-cgi/trace`, ואחר כך 30 שניות המתנה | crypto נטען עם **`sni=plaintext`** ([C7-crypto](evidence/chrome/C7-crypto.cloudflare.com.png)). כל שלושת הדפים נטענו | 4 חיבורי TLS, כולם `why=sni verdict=allow`. **אפס** חיבורים בלי שם ([forwarder](evidence/chrome/C7-noname-block-ech-default-forwarder.txt)). ל-`www.cloudflare.com` לא נראה חיבור חדש (§6) |

בצילומי C4 ו-C7 שורת ה-IP הציבורי הושחרה. לאחר C7 ההגדרות הוחזרו ([C8-restored.txt](evidence/chrome/C8-restored.txt)).

ClientHello של user 10 בזמן תאי Chrome C1–C6 (כל שורות `A027 tls`, 54 ייחודיות). ה-forwarder לא רושם UID, ולכן אלה חיבורים של Chrome ושל שירותי Google יחד: **1534–1827 בתים, כולן `segs=2`, כולן `why=sni`**. בריצה של C2 שלא נשמרה נראה ClientHello של 2207 בתים ל-`www.google.com`, וב-V0 נראו 1.8–2.3 KB. לכן הטווח הזה הוא לא גבול עליון. המונה `udp443_rejected` עלה מ-82 ל-119 במהלך התאים. כל הדפים נטענו ב-TCP (C4: `http=http/2`), כלומר Chrome חוזר מ-QUIC ל-TCP. זמן החזרה לא נמדד.

**ECH:** בהגדרה שנבדקה (DoH כבוי, ה-DNS של המערכת הוא DoT strict), Chrome לא השתמש ב-ECH גם כשמדיניות ה-ECH הייתה בברירת המחדל. ההוכחה היא C7: `crypto.cloudflare.com`, אתר הבדיקה של Cloudflare עם ECH, נטען והראה `sni=plaintext`. ב-C5 השם נראה בגלוי ב-ClientHello. C4 לבדו לא מוכיח דבר, כי ייתכן ש-`www.cloudflare.com` בכלל לא מפרסם ECH. הסבר סביר, שלא אומת: בלי DoH משלו, Chrome לא מקבל רשומות HTTPS (שמהן מגיע מפתח ה-ECH) מה-DNS של המערכת. `EncryptedClientHelloEnabled=false` נשאר במוצר כהגנה נוספת, למקרה שגרסה עתידית של Chrome או של Android כן תקבל את הרשומות.

---

### 3.1 אותו דבר על אמולטור טאבלט (Android 12)

**מה הוגדר:**
- AVD `Tablet_A12` (API 31, תמונת Play, בלי חשבונות), עם Chrome 91.0.4472.114.
- אותה אפליקציה מוגדרת כ-DO, ו-DNS פרטי strict ננעל עם `DISALLOW_CONFIG_PRIVATE_DNS`.
- משתמש ילד חדש (user 10) עם הטאנל ו-Chrome מנוהל: `URLBlocklist=[example.com]`, DoH כבוי.
- רשימת החסימה היא `wikipedia.org`. את תנאי Chrome ההורה אישר בעצמו.

**תוצאות** ([evidence/tablet/](evidence/tablet/)):

| בדיקה | תוצאה |
|---|---|
| example.com | "example.com is blocked", `ERR_BLOCKED_BY_ADMINISTRATOR` |
| example.org | נטען |
| en.wikipedia.org | `ERR_CONNECTION_RESET`. ב-forwarder: `verdict=block` |

**הבדלים מהטלפון:**
- ב-Chrome 91 ה-ClientHello הוא 517 בתים, בחבילה אחת, בלי מפתח פוסט-קוונטי.
- Chrome 91 לא מכיר את `EncryptedClientHelloEnabled` ומתעלם ממנה.

## 4. מסקנות לתוכנית

1. **שתי שכבות, לא אחת:**
   - `URLBlocklist` ב-Chrome נותן דף חסימה ברור ויודע לחסום לפי נתיב.
   - SNI ו-`Host` ב-forwarder חוסמים בכל אפליקציה, אבל הילד רואה רק "החיבור אופס".
   - לכן כל דומיין שההורה חוסם נכתב **לשתיהן**. דומיין שחסום רק ב-forwarder ייראה ב-Chrome כתקלה, ולא כחסימה.
2. **ה-forwarder חייב להרכיב את ה-ClientHello המלא.** בדיקה של החבילה הראשונה בלבד נכשלת פתוח ב-Chrome של היום (כל ה-hello בשתי חבילות). זה נכנס לקוד המוצר כדרישה, עם בדיקות היחידה של הספייק כבסיס.
3. **המלצה: "אין שם" ייחסם כברירת מחדל** (`noName=block`). בלי זה, DoH לפי IP עוקף את הסינון המשפחתי.
   - Chrome ושירותי Google ב-user 10 לא פתחו אף חיבור בלי שם ב-C7. זו דגימה קצרה, של כ-70 שניות.
   - אם אפליקציה מאושרת תיתקע בגלל זה, פותחים לה חריגה לפי IP.
   - זה לא נבדק עם אפליקציות אחרות.
4. **ברשימת המוצר יהיו ספקי DoH ו-DoT ידועים** (כמו `dns.google` ו-`cloudflare-dns.com`, חוץ מ-`family.cloudflare-dns.com` שהמכשיר עצמו משתמש בו). כך אפליקציה לא יכולה לעקוף את ה-DNS המשפחתי עם שרת DNS משלה.
5. **QUIC:** הדחייה הקיימת של UDP 443 מספיקה ל-Chrome. ב-Chrome 145 לאנדרואיד אין מדיניות `QuicAllowed` (A0.3b), ולכן החסימה חייבת להיות ב-forwarder.
6. **Chrome מנוהל עובד בלי חשבון Google**, אבל המסך הראשון שלו מבקש מהילד או מההורה לאשר את התנאים. ההורה מאשר אותו בהתקנה.

## 5. מה לא נבדק

- מכשיר אמיתי, API 31–36, דפדפן אחר, ו-WebView בתוך אפליקציות.
- ילד עם חשבון Google ו-Family Link (המודל המשולב המלא).
- ECH כשהמכשיר מקבל רשומות HTTPS (DoH פעיל, או DNS של מערכת שמחזיר אותן). כש-DoH כבוי, ECH לא הופיע.
- זמן החזרה של Chrome מ-QUIC ל-TCP, וההשפעה על אפליקציות שמחכות ל-timeout של UDP.
- אפליקציות אמיתיות שמתחברות לפי IP, תחת `noName=block`.
- חסימה לפי IP (דומיין שה-SNI שלו אחר, כמו domain fronting). ה-forwarder בודק רק שם.

## 6. דברים לא מוסברים

- בתא V0 (ווטו כבוי), הפתרון של `malware.testcategory.com` אצל הילד נכשל תוך 3 ms (`UnknownHostException`), ולא החזיר `0.0.0.0` כמו בתאים V1 ו-V2 ואצל ההורה. ייתכן שזה מטמון שלילי מהפעלה קודמת. לא נבדק.
- C1: ה-forwarder התיר חיבור TLS ל-`example.com`, אף ש-Chrome חסם את הדף. כנראה חיבור מוקדם (preconnect) מהשורה של הכתובת. זה לא חשף תוכן, אבל זה אומר שה-forwarder לא רואה את `URLBlocklist`, ושתי השכבות לא מסונכרנות.
- C7: הדף של `www.cloudflare.com` נטען בלי חיבור TLS חדש ב-forwarder. הטאנל הופעל מחדש לפני התא, ולכן לא נשאר חיבור ישן. סביר ש-Chrome השתמש שוב בחיבור HTTP/2 של `crypto.cloudflare.com` (connection coalescing, כשהתעודה מכסה את שני השמות). זה לא אומת.
  - **הסיכון:** שם חסום שחולק תעודה ושרת עם שם מותר עלול לעבור בחיבור של השם המותר, בלי SNI משלו.
  - **ההשלכה:** ב-Chrome, `URLBlocklist` הוא השכבה שתופסת את זה. באפליקציות אחרות זה פער של חסימה לפי SNI.

## 7. מצב האמולטור בסוף הספייק

- **שמירה:** האמולטור נשאר כמו שהוא, בלי wipe.
- **ההורה (user 0):** DO עם Private DNS strict.
- **הילד (user 10):**
  - Chrome מאופשר.
  - Chrome מנוהל עם `URLBlocklist=[example.com]`, `DnsOverHttpsMode=off` ו-`EncryptedClientHelloEnabled=false`.
  - הטאנל רץ עם `sni=true http=true noName=allow block=wikipedia.org,crypto.cloudflare.com`, ההגדרות שהוחזרו אחרי C7.
  - הערה: `stop_self` לבדו, כשה-lockdown פעיל, לא הפעיל מחדש את הטאנל (אותו pid ו-uptime). כדי לטעון הגדרות חדשות צריך `lockdown_off`, `stop_self`, `lockdown_on`, `start`, כמו ב-`run27.sh`.
- **מסך:** `svc power stayon true`, ו-`screen_off_timeout` של user 10 מוגדר ל-30 דקות.
