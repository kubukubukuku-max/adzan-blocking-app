# ShalatGuard

Aplikasi Android Native pribadi untuk membantu menjaga fokus saat waktu shalat dengan memblokir semua aplikasi secara otomatis 1 menit sebelum azan di HP dan tablet Android.

## Fitur Utama
- **Blokir Otomatis (H-1 Menit):** Memicu layar pemblokir tepat 1 menit sebelum waktu shalat menggunakan `AlarmManager` (Exact Alarm), `AccessibilityService`, dan `System Overlay`.
- **Mode Whitelist (Default-Block):** Semua aplikasi (termasuk media sosial, browser, dan Pengaturan HP) otomatis diblokir kecuali aplikasi penting yang diizinkan (Telepon, SMS, WhatsApp, Al-Qur'an, M-Banking, dll.).
- **Jadwal Shalat Offline & GPS:** Deteksi lokasi otomatis via Google Location Services dengan perhitungan jadwal shalat offline standar Kemenag RI (Subuh 20°, Isya 18°, Mazhab Syafi'i).
- **Kustomisasi per Waktu Shalat:** Atur durasi blokir dan koreksi jadwal (*ihtiyat* +/- menit) secara terpisah untuk Subuh, Zuhur, Asar, Maghrib, dan Isya.
- **Akses Darurat Anti-Curang:** Membuka blokir sementara (5 menit) mewajibkan mengetik alasan minimal 40 karakter (tanpa *paste*) dan menunggu hitung mundur 15 detik.

## Teknologi
- Kotlin & Jetpack Compose (Material 3)
- Adhan Library (`com.batoulapps.adhan:adhan`)
- Google Play Services Location & DataStore Preferences
- GitHub Actions untuk build APK otomatis
