REMOTE AGENT v4.1 (WI-FI IPv4 + GPS LOKATSIYA + TERMINAL + 4G)
=============================================================

QANDAY ISHLAYDI:
1. GitHub repozitoriyga push qiling -> Actions -> remote-agent-v4.1-apk -> app-debug.apk (~4 MB).
2. Telefonga o'rnatib 1 marta oching va ruxsatlarni yoqib qo'ying:
   - Kamera / Mikrofon / GPS
   - Fonda GPS (Har doim — "Разрешить в любом режиме")
   - Fayl ko'chirish (Terminal), Accessibility va Batareya cheklovini o'chirish
3. Shundan keyin ilovani yopib qo'yishingiz mumkin:
   - Uyda (Wi-Fi): PC v4.1 da IPv4 orqali so'rovsiz 1 soniyada ulanadi.
   - Ko'chada (4G/5G): Agar PC da Cloudflare/Render HTTPS manzili saqlangan bo'lsa,
     telefon 4G ga o'tganda avtomatik tashqi serverga o'tib, GPS va boshqaruvni
     davom ettiradi.
