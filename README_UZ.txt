REMOTE AGENT v2 (ANDROID)
=========================

YANGILIKLAR (v2):
- Kamtar va ixcham bitta tugmali dizayn ("QR Skanerlash va Ulash").
- 1 ta QR skaner -> darhol avto-ulanish (PC da qo'shimcha tasdiqlash shart emas).
- Wi-Fi <-> 4G/5G almashganda 1 soniyada qayta ulanish (NetworkCallback + 15s ping).
- Terminal & Fayl ko'chirish (ls, cd, pwd, info, pull <fayl>, PC dan fayl qabul qilish).
- Fonar yoqish/o'chirish, batareya va tarmoq holatini jonli yuborish.
- .github/workflows/build.yml ichiga tayyor qo'shilgan!

APK YIG'ISH (GITHUB ACTIONS):
1. Ushbu papkani GitHub repozitoriyga push qiling.
2. Actions -> Build APK -> Artifacts -> remote-agent-v2-apk -> app-debug.apk.
