# LYWSD03MMC BLE Bridge

Локальний Android BLE-міст для датчика Xiaomi Mijia `LYWSD03MMC`.

Застосунок:

- знаходить датчик `A4:C1:38:98:6B:39`;
- підключається до GATT-сервісу датчика;
- отримує температуру, вологість і напругу батареї;
- працює як foreground service без відкритого Chrome;
- піднімає локальний HTTP API на `127.0.0.1:8765`;
- намагається автоматично запускатися після перезавантаження телефону;
- збирається у GitHub Actions, тому Android Studio не потрібна.

## Готова конфігурація

| Параметр | Значення |
|---|---|
| Пристрій | `LYWSD03MMC` |
| MAC | `A4:C1:38:98:6B:39` |
| BLE service UUID | `ebe0ccb0-7a0a-4b0c-8a1a-6ff2997da3a6` |
| BLE data UUID | `ebe0ccc1-7a0a-4b0c-8a1a-6ff2997da3a6` |
| HTTP API | `http://127.0.0.1:8765/api/latest` |

## 1. Завантаження проєкту на GitHub

1. Розпакуйте ZIP на комп'ютері.
2. Відкрийте GitHub у браузері.
3. Створіть новий порожній репозиторій, наприклад `lywsd-ble-bridge`.
4. Не додавайте автоматично README, `.gitignore` або ліцензію.
5. У репозиторії натисніть **Add file → Upload files**.
6. Перетягніть **весь вміст** розпакованої папки, включно з `.github`.
7. Натисніть **Commit changes**.

Важливо: у корені репозиторію мають бути `settings.gradle.kts`, `build.gradle.kts`, папка `app` і папка `.github`.

## 2. Збірка APK

Після завантаження файлів workflow запускається автоматично.

Також його можна запустити вручну:

1. Відкрийте вкладку **Actions**.
2. Виберіть **Build Android APK**.
3. Натисніть **Run workflow**.
4. Дочекайтеся зеленої позначки завершення.
5. Відкрийте завершений запуск.
6. У секції **Artifacts** завантажте `LYWSD-BLE-Bridge-APK`.
7. Розпакуйте artifact ZIP — всередині буде:
   - `LYWSD-BLE-Bridge-debug.apk`;
   - `SHA256SUMS.txt`.

Debug APK уже підписаний стандартним debug-ключем і придатний для ручного встановлення.

## 3. Встановлення на Android

1. Передайте APK на телефон.
2. Дозвольте встановлення з невідомого джерела для файлового менеджера або браузера.
3. Встановіть APK.
4. Запустіть **LYWSD BLE Bridge**.
5. Увімкніть Bluetooth.
6. Натисніть **Запустити BLE-сервіс**.
7. Надайте дозволи:
   - Nearby devices / Пристрої поблизу;
   - Bluetooth;
   - сповіщення — бажано дозволити, щоб foreground service був видимим.

Після першого запуску Chrome більше не потрібний.

## 4. Перевірка з Termux

```bash
pkg install -y curl jq
curl -s http://127.0.0.1:8765/api/health | jq
curl -s http://127.0.0.1:8765/api/latest | jq
```

Приклад відповіді:

```json
{
  "ok": true,
  "service_running": true,
  "connected": true,
  "available": true,
  "status": "Дані отримано",
  "device_name": "LYWSD03MMC",
  "device_address": "A4:C1:38:98:6B:39",
  "temperature_c": 24.73,
  "humidity_percent": 51,
  "battery_mv": 2981,
  "raw_hex": "a9 09 33 a5 0b",
  "rssi": -63,
  "updated_at": "2026-07-27T20:15:32Z",
  "error": null,
  "api": "http://127.0.0.1:8765/api/latest"
}
```

## 5. Читання з Python у Termux

```python
import json
import urllib.request

URL = "http://127.0.0.1:8765/api/latest"

with urllib.request.urlopen(URL, timeout=5) as response:
    data = json.load(response)

if data.get("available"):
    print(f"Температура: {data['temperature_c']:.2f} °C")
    print(f"Вологість:   {data['humidity_percent']} %")
    print(f"Батарея:     {data['battery_mv']} мВ")
else:
    print("Дані ще не отримані:", data.get("status"))
```

## 6. Налаштування Android для стабільної роботи

У системних налаштуваннях застосунку рекомендується:

- встановити використання батареї **Без обмежень**;
- дозволити фонову роботу;
- не використовувати системну кнопку «Примусово зупинити»;
- залишити постійне сповіщення foreground service;
- після перезавантаження один раз розблокувати телефон.

Деякі оболонки Xiaomi, Samsung, Realme та інших виробників можуть окремо обмежувати автозапуск. У такому разі дозвольте автозапуск вручну у системних налаштуваннях.

## 7. Зміна MAC-адреси

Відкрийте файл:

```text
app/src/main/java/com/example/lywsdbridge/SensorState.kt
```

Змініть:

```kotlin
const val TARGET_MAC = "A4:C1:38:98:6B:39"
```

Після коміту GitHub Actions збере новий APK.

## API

### `GET /api/health`

Перевірка локального HTTP-сервера.

### `GET /api/latest`

Останнє вимірювання і поточний стан BLE-з'єднання.

### `GET /api/status`

Аліас для `/api/latest`.

## Важливі обмеження

- Застосунок використовує точну MAC-адресу одного датчика.
- Android завжди показує foreground notification під час роботи.
- Після «Примусово зупинити» Android не дозволить автоматичний запуск до ручного відкриття застосунку.
- Автозапуск залежить від політик енергозбереження конкретної оболонки Android.
- API навмисно слухає лише `127.0.0.1`, тому доступний застосункам на цьому телефоні, але не іншим пристроям у мережі.
