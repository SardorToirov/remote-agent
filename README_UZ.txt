REMOTE AGENT — ANDROID ILOVA (KOTLIN + ANDROID STUDIO)
======================================================

1. APK YIG'ISH (ANDROID STUDIO)
   - Arxivni istalgan papkaga oching (Extract All).
   - Android Studio -> Open -> `remote_control_android` papkasini tanlang.
   - Gradle Sync tugashini kuting (birinchi marta Android Studio Gradle va
     kutubxonalarni o'zi yuklab oladi).
   - Agar AGP/Gradle yangilash so'rasa, mavjud holatda qurib ko'ring yoki
     Android Studio tavsiya qilgan versiyaga moslang.
   - Yuqori menyu: Build -> Build Bundle(s) / APK(s) -> Build APK(s).
   - Tayyor APK: `app/build/outputs/apk/debug/app-debug.apk`.

2. TELEFONGA O'RNATISH VA ULASH
   - APK ni telefoningizga yuborib o'rnating.
   - Ilovani oching, telefon nomini yozing.
   - "1-QADAM: QR kodni skaner qilish" tugmasini bosib, PC boshqaruv
     paneldagi QR kodni skaner qiling.
   - PC panelda yangi telefon "pending" holatida chiqadi -> "Tasdiqlash"
     tugmasini bosing. Telefon bir necha soniyada "Online" bo'ladi.
   - "2-QADAM" dagi ruxsatlarni yoqing:
     * Kamera / Mikrofon / Bildirishnoma
     * Accessibility (Android 13+ da "Cheklangan sozlamalar" chiqsa:
       Sozlamalar -> Ilovalar -> Remote Agent -> 3 nuqta ->
       "Cheklangan sozlamalarga ruxsat berish")
     * Batareya cheklovini o'chirish (fonda uxlab qolmasligi uchun)
     * Ekran ulashishga ruxsat berish

3. MUHIM ESLATMA (ANDROID 14+ VA TUNNEL)
   - Android 14+ xavfsizlik qoidasi bo'yicha har safar ekran ulashishni
     yangidan boshlash uchun ruxsat tasdiqlanadi (PC dan "Ekranni ko'rish"
     bosilganda telefonga bildirishnoma keladi).
   - Android 14+ ilova fonda uzoq turganda kamera/mikrofonni fonda yoqishni
     cheklashi mumkin — bunday holda avval ilovani ochib ko'rish yoki
     doimiy ishlatishda bildirishnoma orqali faollashtirish kerak bo'ladi.
   - Agar `trycloudflare.com` tunnelini yopib qayta yoqsangiz, URL
     o'zgaradi -> ilovada "Bog'lanishni tozalash" ni bosib, yangi QR ni
     skaner qilasiz. Doimiy domen/VPS bo'lsa, QR bir marta skaner qilinadi.
