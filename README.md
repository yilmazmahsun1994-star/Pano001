# Pano001 - yüksek çözünürlüklü panorama

Android 10 ve üzeri, Camera2 destekli cihazlar için yüksek çözünürlüklü panorama uygulaması.

## İndirme
[Pano001-v1.0.0 APK'sını GitHub Releases sayfasından indirin](https://github.com/yilmazmahsun1994-star/Pano001/releases/latest). APK, CI debug anahtarıyla imzalanır; farklı anahtarla imzalı bir kurulumun üzerine yüklenemez.

## Özellikler
- **13 MP kareler:** Camera2 ile her kare, 3072×4096'ya en yakın 4:3 sensör çözünürlüğünde JPEG (%98) olarak yakalanır.
- **AE/AWB/AF kararlılığı:** Panorama başlamadan pozlama ve odak kararlı duruma gelene kadar beklenir; kareler boyunca pozlama/beyaz dengesi ve desteklenen cihazlarda odak kilitli kalır.
- **Hassas kılavuz:** Merkez nişangâhı, derece çizgileri, seviye ufku ve çekim adımı ilerleme yayı.
- **Ayarlanabilir çekim:** Örtüşme, eğim toleransı, en fazla kare sayısı, kılavuz ayrıntısı ve HEIC/JPEG biçimi Ayarlar'dan seçilir.
- **Sensör destekli otomatik çekim:** Sağa da sola da dönebilirsiniz. Cihaz eğim toleransının dışındaysa otomatik çekim bekletilir. *EK KARE ÇEK* ile elle de kare eklenir.
- **Hizalama:** Jiroskop tahmini, 1/8 ölçekten tam çözünürlüğe inen normalize korelasyonla 1 piksel adımına inceltilir. Dokusuz sahnede jiroskop tahmini kullanılır.
- **GPU:** OpenGL ES 3 ile silindirik projeksiyon. GPU hata verirse aynı işlem CPU'da yapılır.
- **CPU/RAM:** Hizalama ve harmanlama tüm çekirdeklere bölünür. Sonuç 16 satırlık bantlar halinde hesaplanır; Java heap kullanımı panorama genişliğiyle patlamaz.
- **Çıktı:** `DCIM/Pano001` klasörüne HEIC veya JPEG (%98). 16.384 pikselden geniş panoramalar ya da HEIC kodlayıcının reddettiği boyutlar otomatik olarak JPEG kaydedilir.

## Kullanım
1. Telefonu dik tutun ve **PANORAMA BAŞLAT**'a dokunun.
2. Telefonu kendi ekseni etrafında, yavaşça ve düz çevirin. Kareler otomatik çekilir (en fazla 20 kare).
3. **Birleştir**'e dokunun.

Yakın nesnelerde (yaklaşık 1–2 m) paralaks nedeniyle birleşim izi kalabilir: telefonu kolunuzla taşımak yerine kameranın etrafında döndürün.

**Ayarlar:** Örtüşmeyi %30–60 arasında, eğim sınırını 5°/8°/10°/15° seçeneklerinden, kare sayısını 10/15/20 arasından seçin. Ayrıntılı derece kılavuzlarını ve HEIC çıktısını açıp kapatabilirsiniz. Değişiklikler cihazda saklanır.

## Kod yapısı
| Dosya | Görev |
|---|---|
| `MainActivity.kt` | Arayüz, ayarlar ve çekim akışı |
| `PanoramaGuideView.kt` | Nişangâh, açı çizgileri ve seviye kılavuzu |
| `Camera2Controller.kt` | Kamera; tüm durumu tek iş parçacığında |
| `SensorTracker.kt` | Yön (yaw/pitch/roll) ve kapsanan açı |
| `PanoramaEngine.kt` | Açma → warp → hizalama → harmanlama akışı |
| `StitchMath.kt` | Android'den bağımsız panorama matematiği |
| `GpuWarpPipeline.kt` | OpenGL ES silindirik projeksiyon |
| `MediaSaver.kt` | HEIC/JPEG kaydı |

## Derleme
**Android Studio:** Klasörü açın, senkronizasyonu bekleyin, **Build → Build APK(s)**.

**Komut satırı:** `./gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`

**GitHub Actions:** Her push'ta testler, lint ve APK derlemesi çalışır. Actions sekmesinden `Pano001-debug-apk` artefaktını indirebilirsiniz. Yayınlanan Release APK'sı debug anahtarıyla imzalanır.

## Testler
- `./gradlew testDebugUnitTest`: hizalama, harmanlama ve sensör matematiği (cihaz gerekmez).
- `./gradlew connectedDebugAndroidTest`: GPU, EXIF, uçtan uca birleştirme, galeri kaydı ve gerçek kamerayla çekim akışı (telefon veya emülatör gerekir).
