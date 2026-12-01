# Simple Cast - Universal Smart TV & LG TV Cast App (v2.5)

![Simple Cast Icon](app/src/main/res/drawable/app_icon.jpg)

**Simple Cast** е съвременно, високопроизводително Android приложение, разработено на **Kotlin + Jetpack Compose**, предназначено за предаване на уеб видеа, локална галерия, IPTV канали и екранно огледало към **LG webOS TV, Android TV, Google TV, Philips, Sony, Samsung Tizen, TCL, Xiaomi TV Box и Chromecast**.

---

## 🚀 Какво е новото във версия v2.5

* 📺 **Пълна поддръжка за по-нови LG webOS телевизори (webOS 6 / 22 / 23 / 24 / 25+)**:
  * Добавено е SSDP откриване на `urn:lge-com:service:webos-second-screen:1` с автоматично обединяване по IP адрес (телевизорите се откриват дори без активен DLNA AVTransport).
  * Вграден `WebOsSsapClient` през шифрован WebSocket (`wss://:3001`) с автоматичен fallback към `ws://:3000` за по-стари модели и модерно сдвояване без блокирани сертификати (`client-key` се пази локално след първото приемане на телевизора).
  * Нов локален **HLS.js TV Player** (`/tvplayer` с вграден `hls.min.js`), отварян автоматично в браузъра на webOS телевизора, за надеждно възпроизвеждане на live IPTV канали (`.m3u8`) с дистанционно управление и синхронизиран Play/Pause/Stop и превключване на канали от телефона.
* 📡 **Обновен Free IPTV таб (`https://iptv.org.ua/iptv/avto-full.m3u`)**:
  * Обновен URL към актуалната плейлиста с подобрени браузър хедъри, проследяване на редиректи и бутон **Retry Loading** при мрежова грешка.
  * Поддръжка за `#EXTVLCOPT:http-user-agent` и `http-referrer`, падащо меню с категории (напр. *Болгария 🇧🇬*, *SPORT 🏆*, *KINO ZAL*) и директен бутон **📺 Cast to TV** до **▶ Preview**.
  * Проксито вече разпознава `#EXTM3U` манифести и при стриймове без `.m3u8` разширение в URL адреса.

---

## 🌟 Основни Модули и Функционалности

### 1. 🖼️ Local Gallery Cast
* **SSDP Multicast Discovery**: Автоматично открива налични телевизори в същата Wi-Fi мрежа (UDP 239.255.255.250:1900).
* **Local HTTP Server**: Вграден NanoHTTPD сървър (`http://<PHONE_IP>:8080/media/<id>`) с поддръжка за HTTP Range (bytes=X-Y) за стрийминг на снимки и видеа от телефона.
* **Правилна ориентация & Fullscreen**: Видеата от галерията се предават с правилно съотношение на страните, пълен екран и без завъртане на всички марки телевизори.

### 2. 🌐 Web Video Cast (Media Sniffer + Anti-AdBlock)
* **Media Sniffer**: Автоматично прихваща `.m3u8`, `.mp4`, `.mpd`, `.webm` видео адреси от уеб страници.
* **Ad Blocker & Anti-AdBlock Defuser**: Блокира рекламни домейни и изчиства анти-адблок банерите.
* **HTTPS Proxy & HLS Rewriter**: Пренаписва сегментите на `.m3u8` манифестите през локалния сървър за телевизори, които не поддържат HTTPS DLNA.

### 3. 📺 Free IPTV Web Portal
* Достъп с един бутон (**Free IPTV**) до интерактивен каталог с канали и филми.
* Вградена бърза търсачка по заглавие и филтър по категория.
* Вграден плейър за преглед на телефона + директен бутон **📺 Cast to TV** към телевизора.

### 4. 📱 Screen Share (Screen Mirroring)
* **MediaProjection API**: Заснемане на екрана и звука на телефона в реално време (Foreground Service).
* **Miracast / Screen Share**: Бърз достъп до системните настройки за безжичен дисплей (`Settings.ACTION_CAST_SETTINGS`).

### 5. 🎨 Jetpack Compose UI
* Модерен тъмен интерфейс с LG Velvet Red & Neon Cyan акценти.
* Заключена вертикална ориентация (Portrait mode) за максимално удобство.
* Активен контролен мини-плейър (Play/Pause/Stop/Disconnect).

---

## 📥 Изтегляне (Download APK)

Можете да изтеглите готовата компилирана версия директно от репозиторито:
* 📦 **[SimpleCast-v2.5-debug.apk](SimpleCast-v2.5-debug.apk)**

---

## 🛠️ Сглобяване от сорс код (Build & Run)

```bash
# Клониране на хранилището
git clone https://github.com/Stoyan377/SimpleCast.git
cd SimpleCast

# Сглобяване на debug APK с Gradle
./gradlew assembleDebug
```

Сглобеният APK файл се създава в `app/build/outputs/apk/debug/app-debug.apk`.
