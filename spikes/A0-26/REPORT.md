# ספייק A0.26: DNS פרטי של המכשיר יחד עם הטאנל, במשתמש של ילד בן 13 ומעלה

**שאלה:** במודל המשולב, האם ה-DNS הפרטי במצב strict (שהוגדר על ידי ה-Device Owner) חל גם על רשת ה-VPN של הטאנל שלנו, כך שה-DNS של הילד יוצא כ-DoT (TCP 853) בתוך הטאנל, וה-forwarder לא רואה שמות דומיינים?

**תשובה קצרה:** **כן, על אמולטור API 37.** בתנאי strict, רשת ה-VPN מקבלת `UsePrivateDns: true` עם `family.cloudflare-dns.com`, וה-DNS של הילד יוצא כ-DoT ל-1.0.0.3 / 1.1.1.3 בתוך הטאנל. ה-forwarder רואה רק את ה-SNI של החיבור (`family.cloudflare-dns.com`), ולא את השמות שהילד מבקש. לכן ה-forwarder לא יכול לסנן לפי שם בתנאי strict. חסימת 853 במצב strict גורמת לכשל DNS לילד (בלי חזרה ל-53), ולא נמצאה חזרה לפורט 53 בתנאי strict.

הכול על **AOSP emulator, Android 17 (API 37), `Medium_Phone_API_37.0`, Google APIs, בלי חשבון Google**. לא נבדק על מכשיר אמיתי ולא על API 31. כל מספר כאן מגובה בקובץ תחת [evidence/cells/](evidence/cells/), אלא אם מסומן אחרת.

---

## 1. סביבה ושיטה

| פריט | ערך |
|---|---|
| מכשיר | `emulator-5580`, AVD `Medium_Phone_API_37.0`, Android 17 (API 37), build `CE2A.260420.051.A2` |
| DO | `com.webfilter.spike.a026` על user 0 (`dpm set-device-owner`, בניסיון שני; הניסיון הראשון נדחה בגלל "accounts", ללא חשבונות ב-user 0) |
| ילד | user 10, נוצר ב-`createAndManageUser` מה-DO (`UserHandle{10}`); ה-DPC הוא ה-Profile Owner שלו. Always-on lockdown ב-user 10 |
| Probe | `com.webfilter.spike.a026.probe` מותקן ב-user 0 וב-user 10. בדיקות ה-probe נעשות כשהאפליקציה בחזית |
| Private DNS | `setGlobalSetting` מה-DO: `private_dns_mode` = `hostname` + `family.cloudflare-dns.com` (strict), `opportunistic`, או `off`. לא נעשה שימוש ב-`setGlobalPrivateDnsModeSpecifiedHost` (נחסם, כמו ב-A0.22/A0.24) |
| הגבלה | `DISALLOW_CONFIG_PRIVATE_DNS` מה-DO, נוסף לפני המטריצה (readback = true, [evidence/03-restriction.txt](evidence/03-restriction.txt)) |
| Forwarder | הקוד של A0.21 בהרחבות: מצב 853 (relay / rst / drop), `addDnsServer` on/off, רישום כל SYN, כל qname של DNS רגיל, SNI של 853, ומונים של 853. בלי watchdog (לא נדרש לשאלה) |
| בנייה | Gradle נכשל על המארח עם `Unable to establish loopback connection` (ה-loopback של Gradle מנסה כתובות `fe80::…%scope` שWindows דוחה). הבנייה נעשתה עם [scripts/build26.sh](scripts/build26.sh), אותן גרסאות (Kotlin 2.0.21, android-36 jar, build-tools 36.0.0). בדיקות יחידה: **38/38 עברו** ([evidence/build-manual-2.log](evidence/build-manual-2.log)) |

### 1.1 תיאור מטריצה

כל תא (cell) מריץ את אותה רצף, אחרי אתחול קר של האמולטור (בלי `-wipe-data`; ה-DO והפרופיל נשמרו):

1. **שער (gate):** ה-parent (user 0, בלי VPN) חייב לפתור `example.org` ו-`malware.testcategory.com` ול-`0.0.0.0` (בתנאי strict). אם השער נכשל: איפוס של ה-Private DNS (off ואז hostname) ובדיקה שנייה. תא שלא עובר את השער מסומן כפסול.
2. **הגדרה:** מצב Private DNS של התא, והקובץ `tunnel.cfg` של הילד (מצב 853 ו-`addDnsServer`). lockdown ו-start. המתנה ל-`establish ok`.
3. **גלישה של הילד** (user 10, probe בחזית): `en.wikipedia.org`, `example.org`, `malware.testcategory.com`, שם חדש (`x<ts>.example.org`, לא נפתר קודם, תוצאה צפויה NXDOMAIN), וחיבור TCP ישיר ל-`1.1.1.3:853`.
4. **בדיקת הורה** (user 0, בלי VPN): אותם שמות לבדיקה שהמכשיר עדיין מחיל Private DNS על ה-parent.
5. `dumpsys connectivity` (לפני ואחרי), ולוג מלא של ה-forwarder.

**הערה על תוצאות שנפסלו:** המטריצה הראשונה נפסלה. ה-parent נכשל אחרי תא C2 בכל התאים שאחריו, והשער (שנוסף לפי בקשת ה-parent session) אישר שהמצב בתוך האמולטור נשבר. התאים ממטריצה זו לא נספרים. התאים שנשמרו מהריצה הזו נמצאים ב-[evidence/cells-run2-tainted-after-C4/](evidence/cells-run2-tainted-after-C4/) לתיעוד בלבד. גם ריצה ראשונה של C1 בבידוד נפסלה (הגדרות הטאנל לא נשלחו אחרי האתחול, ה-child לא היה בחזית), ותוצאותיה הוחלפו.

---

## 2. מטריצה (תא × מה ה-forwarder רואה × תוצאה בחריגה 853)

כל התאים עברו את השער (ראו `00-gate/status.txt` בכל תיקייה). לכל תא שני דברים מדווחים: מה ה-forwarder רואה, ומה הילד מקבל.

| תא | Private DNS | 853 | addDnsServer | מה ה-forwarder רואה | הילד: DNS | הילד: TCP ל-1.1.1.3:853 | parent (user 0) |
|---|---|---|---|---|---|---|---|
| **C1** | strict | relay | כן | **לא שמות.** DoT: SNI = `family.cloudflare-dns.com` ל-1.0.0.3 ו-1.1.1.3 | `en.wikipedia.org` ✔ (לא נחסם), `example.org` ✔, `malware.testcategory.com` → `0.0.0.0` ✔ | מתחבר | `0.0.0.0` ✔ |
| **C2** | strict | RST | כן | 3 SYN ל-853 נדחו (`tcp853_rst=3`), בלי qname של הילד (רק `family.cloudflare-dns.com` של ההגדרה) | **כולם נכשלים** אחרי ~4.25 s | ECONNREFUSED | `0.0.0.0` ✔ |
| **C3** | strict | relay | לא | כמו C1: SNI בלבד, בלי qname | כמו C1 ✔ | מתחבר | `0.0.0.0` ✔ |
| **C4** | strict | RST | לא | 3 SYN ל-853 נדחו; **לא נראה אף qname של הילד** | ✔ (ראו §4.1, לא מוסבר) | ECONNREFUSED | `0.0.0.0` ✔ |
| **C5** | opportunistic | relay | כן | **שמות רגילים (UDP 53) נראים**: `en.wikipedia.org`, `example.org`, `malware.testcategory.com` ל-10.8.0.1; גם SYN ל-10.8.0.1:853 שלא נענה (`dot sni=none`) | `en.wikipedia.org` ✘ (ה-forwarder חוסם: `dns_blocked`), `example.org` ✔, `malware.testcategory.com` → כתובת אמיתית (ללא סינון משפחתי) | מתחבר | כתובת אמיתית (ללא סינון) |
| **C6** | opportunistic | RST | כן | שמות רגילים נראים (`dns_qname_seen=24`), `dns_blocked=2` | כמו C5 | ECONNREFUSED | כתובת אמיתית |
| **C7** | off (בקרה) | relay | כן | שמות רגילים נראים (`dns_qname_seen=14`) | כמו C5 | מתחבר | כתובת אמיתית |
| **C8** | strict | drop | כן | 23 SYN ל-853 נשמטו, כולל שידורים חוזרים (`tcp853_drop=23`) | **כולם נכשלים** (~4.3 s לכל שם שנפתר דרך netd) | timeout 5 s | `0.0.0.0` ✔ |

**שם חדש** (`x<ts>.example.org`) נכשל בכל התאים: זה NXDOMAIN צפוי, לא כשל. הוא מאשר שהשאילתה הגיעה לשרת (בתאים עם שמות רגילים) ולא נענתה מ-cache.

---

## 3. מה זה אומר לשאלה

### 3.1 האם ה-forwarder מאבד שמות בתנאי strict?
**כן (C1, C3).** ברשת ה-VPN של הילד: `UsePrivateDns: true`, `PrivateDnsServerName: family.cloudflare-dns.com`, `ValidatedPrivateDnsAddresses: [1.0.0.3,1.1.1.3]` ([C1/06](evidence/cells/C1-strict-adddns-relay/06-dumpsys-tunnel-up.txt), [C3/06](evidence/cells/C3-strict-noadddns-relay/06-dumpsys-tunnel-up.txt)). החיבורים ל-853 נראים ב-forwarder עם SNI בלבד. אין אף qname של הילד ב-UDP 53.

**הוכחה מהתאים:** בתא C1, `en.wikipedia.org` נפתר ל-IP אמיתי למרות שהרשימה של ה-forwarder חוסמת `wikipedia.org` (בתאים C5–C7 אותה רשימה חוסמת, `dns_blocked=2`). כלומר בתנאי strict הרשימה של ה-forwarder עוקפת לחלוטין. מה שכן פועל הוא הסינון של ה-DNS המשפחתי (`malware.testcategory.com` → `0.0.0.0`), וזה קורה בצד השרת, לא ב-forwarder.

### 3.2 מה קורה כשחוסמים 853 במצב strict?
**הילד נופל ל-DNS (C2, C8), בלי חזרה ל-53.** לא נראה UDP 53 של הילד בתאים C2 ו-C8 (ב-C2 `dns_qname_seen` רק 2 תנועות מערכת). Android במצב strict לא חוזר ל-53. הזמן עד הכשל: ~4.25 s לכל שם בתא C2, ~4.3 s בתא C8 (ככל הנראה ה-timeout של netd; לא מאומת). הדפדפן לא נבדק (ראו §5), אבל מה שה-probe רואה הוא כשל DNS מלא.

**חוץ מזה:** ה-parent לא מושפע מחסימת 853 של הילד (התאים C2 ו-C8: `0.0.0.0` ✔).

### 3.3 האם `addDnsServer` משנה?
**כשה-853 עובר (relay): לא.** C1 (עם addDns) ו-C3 (בלי) נותנים אותה תוצאה: DoT דרך הטאנל, וה-forwarder רואה רק SNI.

**כשה-853 נחסם: כן, וזה ממצא חשוב (תוקן בבדיקה של ה-parent session).**
- ב-C2 (עם addDns), ה-DNS של הילד נכשל, כלומר נכשל סגור.
- ב-C4 (בלי addDns), הילד קיבל תשובות, כולל `0.0.0.0` מהמסנן המשפחתי של Cloudflare, וה-forwarder לא ראה אף שאילתה ולא העביר אף זרימה של 853.
- ב-dumpsys של C4, ל-`tun0` יש `DnsAddresses: [ ]` ואין לו `ValidatedPrivateDnsAddresses`, ואילו ל-`eth0` ול-`wlan0` יש DoT מאומת ל-1.0.0.3 ו-1.1.1.3.

**ההסבר הסביר (לא מאומת):** כש-VPN לא מצהיר על שרתי DNS, netd משתמש ב-DNS של הרשת שמתחת לטאנל, מחוץ לטאנל ובלי שה-forwarder רואה את זה. זו תעבורת מערכת של netd, ולכן זה מתחבר להחלטה מ-A0.20 על תעבורת מערכת.

**כלל למוצר:** תמיד לקרוא ל-`addDnsServer`.

### 3.4 מצב opportunistic (C5, C6)
**שמות רגילים נראים ל-forwarder.** ה-DoT של opportunistic מנסה לפנות לשרת ה-DNS של הטאנל (10.8.0.1:853), ה-forwarder לא עונה לזה (`dot sni=none`), ולכן Android חוזר ל-UDP 53 דרך הטאנל. התוצאה: ה-forwarder רואה כל שם, וה-parent מקבל כתובות אמיתיות (ללא סינון משפחתי). ב-C5 ו-C6 ה-forwarder חוסם את `en.wikipedia.org` לפי הרשימה שלו (`dns_blocked`), כלומר בתנאי הזה הסינון שלנו עובד, אבל בלי הסינון של ה-DNS המשפחתי.

### 3.5 בקרה (C7, Private DNS off)
כמו opportunistic: שמות רגילים נראים ב-forwarder (`dns_qname_seen=14`), וה-`malware.testcategory.com` של הילד והמכשיר נפתר לכתובת אמיתית. זה מאשר שהתוצאה `0.0.0.0` בתאים strict נובעת מה-Private DNS, לא מהאמולטור.

### 3.6 מסקנה לתוכנית (ה-hybrid model)

- **ה-forwarder של הילד 13+ לא יכול לסנן לפי שם בתנאי strict.** זה אישור של ההשערה. הדרך היחידה שהשמות נשארים גלויים לנו היא מצב opportunistic (או off), ובמצב כזה אין סינון DNS משפחתי, וה-forwarder צריך לספק את כל הסינון לבד.
- **אסור לחסום 853 בתנאי strict.** זה משבית את ה-DNS של הילד (C2, C8).
- **תמיד `addDnsServer`** (C4, §3.3). בלי זה, ה-DNS של הילד עלול לצאת מחוץ לטאנל.
- **שרת DoT ב-Hub (ספייק 23) לא פותר את זה לבד.** זו הערה של ה-parent session, והיא לא נבדקה.
  - **זהות:** כל שאילתות ה-DoT יוצאות מ-netd של אותו מכשיר, גם מרשת ההורה וגם מהטאנל של הילד. השרת יראה שמות, אבל לא ידע אם השאילתה של ההורה, של ילד מגיל 13 או של ילד מתחת לגיל 13.
  - **מחוץ לבית:** במצב strict, כשה-Hub לא זמין אין DNS בכלל. בטאבלט, שמחובר רק לרשת הביתית, זה מקובל. בטלפונים זה שובר את הרשת.
  - **תעודה:** צריך שם ציבורי ותעודה ש-Android מקבל.
- **מצב opportunistic (C5–C7) לא פותר את זה.** הוא מבטל את ה-DNS המשפחתי גם להורה וגם לילד מתחת לגיל 13, שבמשתמש שלו (Family Link) אין טאנל שלנו.
- **מה שנשאר לכללי שמות במשתמש של ילד מגיל 13:** מדיניות Chrome מנוהל (`URLBlocklist`/`URLAllowlist`, שעובדת בלי DNS, ראו A0.3b), ו-SNI/IP ב-forwarder לשאר האפליקציות, עם הפערים מ-A0.20. ההחלטה של המשתמש.

---

## 4. ממצאים שלא הוסברו

### 4.1 C4: הילד הצליח ב-DNS בלי שה-forwarder ראה שאילתה
בתא C4 (strict, 853 נדחה, בלי addDns) שמות הילד נפתרו (`en.wikipedia.org`, `example.org`, `malware.testcategory.com` → `0.0.0.0`), אבל ה-forwarder לא רשם אף qname של הילד, וכל 3 ה-SYN ל-853 נדחו. ההסבר הסביר נמצא ב-§3.3: ל-`tun0` אין DNS, ולכן netd השתמש ב-DoT המאומת של הרשת שמתחת לטאנל. **המסלול עצמו לא מאומת** (לא הוקלטה תעבורה על `eth0`). [evidence/cells/C4-strict-noadddns-rst/08-child-forwarder-trace.txt](evidence/cells/C4-strict-noadddns-rst/08-child-forwarder-trace.txt)

### 4.2 שבירת המצב המשותף בין התאים
בהרצה הראשונה (לפני השער) ה-parent נכשל בכל התאים שאחרי C1. אחרי אתחול קר ותיקון, ה-parent חזר בתאים שרצו בבידוד. זה נשאר **לא מוסבר**: הסיבה המדויקת לשבירה לא זוהתה (ה-`dumpsys` לא הראה שינוי ב-eth0 מלבד `UsePrivateDns`). השער נוסף כדי לא לספור תאים שבורים.

### 4.3 כשלי הורה בבידוד (C5, C7 בריצה הראשונה)
בריצה הבידודית הראשונה ה-parent נכשל ב-C5 ו-C7 (שם ה-ms היו 0–4 ms). בהרצה חוזרת על אותם תאים (עם השער) ה-parent עבד בשני התאים. לא נמצאה סיבה.

---

## 5. מה לא נבדק או לא מאומת

- **Chrome בתוך user 10: לא נבדק.** מסך ההתחלה של Chrome דורש אישור תנאים, ולא עברנו אותו בדגלים. התוצאות כאן מבוססות על `getaddrinfo` ועל חיבור TCP של ה-probe בלבד.
- **מכשיר אמיתי ו-API 31: לא נבדק.** הכול על אמולטור API 37.
- **`dumpsys dnsresolver` לא זמין** על התמונה הזו (`Can't find service: dnsresolver`). מצב ה-Private DNS לכל רשת נלקח מ-`dumpsys connectivity` (LinkProperties: `UsePrivateDns`, `PrivateDnsServerName`, `ValidatedPrivateDnsAddresses`).
- **DoT מעל IPv6:** לא נבדק. ה-forwarder דוחה כל IPv6 (`v6_rejected`), וה-netd ניסה IPv6 ב-DoT לפעמים.
- **חסימת 853 בתנאי drop מול RST בזמן**: נמדד רק כשל הכולל (C2 ו-C8 כשלו). זמנים של האפליקציה לא נבדקו בדפדפן.
- **הבנייה:** לא נבנה עם Gradle אלא עם הסקריפט, כך שלא נוצרו קבצי TEST-*.xml של Gradle. תוצאות הבדיקות הן מ-JUnit (38/38, [build-manual-2.log](evidence/build-manual-2.log)).
- **הסיבה לשבירת ה-parent בריצה הראשונה (§4.2)** ו**הדרך של הילד ב-C4 (§4.1)**: לא מאומתות.
- **ECH, SNI מפוצל, ו-DoT מעל QUIC (853 UDP):** לא נבדקו.

---

## 6. קבצים

- קוד: [kotlin/](kotlin/) (`app/` ה-DPC וה-forwarder, `probe/` האפליקציה השנייה). בדיקות: `app/src/test/kotlin/com/webfilter/spike/a026/`
- בנייה: [scripts/build26.sh](scripts/build26.sh). מטריצה: [scripts/run26.sh](scripts/run26.sh). הרצה בבידוד עם cold boot לכל תא: [scripts/isolated26.sh](scripts/isolated26.sh)
- ראיות לכל תא: [evidence/cells/](evidence/cells/) (לכל תא: `00-gate`, `01`–`04` הגדרות, `05` לוג הטאנל, `06` dumpsys, `07` ו-`09` תוצאות הילד וההורה, `08` לוג forwarder, `10` dumpsys אחרי)
- תיעוד הרצות: [evidence/STATE.md](evidence/STATE.md). הרצה שנפסלה: [evidence/cells-run2-tainted-after-C4/](evidence/cells-run2-tainted-after-C4/)
- לא בוצע commit. תיקיית `scratch/` (לוגים מלאים של logcat) מוחרגת ב-`.gitignore`.
