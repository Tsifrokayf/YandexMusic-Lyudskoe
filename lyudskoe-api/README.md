# ЛЮДСКОЕ Lossless API (для сторонних приложений)

> **Важно:** API использует официальную авторизацию Яндекс Музыки (`Authorization: OAuth <token>`) и **не обходит подписку Яндекс Плюс и DRM**. Для получения потоков `FLAC / Lossless` с серверов Яндекса требуется ваш собственный действующий OAuth-токен с активной подпиской Яндекс Плюс.

Лёгкий Python SDK, HTTP REST API (с OpenAPI 3.0) и **drop-in прокси `/ym`** без сторонних зависимостей (Python 3.9+ stdlib), позволяющий **любым сторонним приложениям** получать настоящий **Lossless FLAC / FLAC-MP4** вместо урезанного MP3 192/320 + треки и тексты без цензуры.

---

## 3 способа подключить стороннее приложение

### Способ 1 — Drop-in прокси `/ym` (для уже готовых клиентов, без правки их кода!)
Если стороннее приложение ходит на `https://api.music.yandex.net` (например, `yandex-music-api`, плагин Kodi, боты, десктопные плееры), просто поменяйте базовый URL на **`http://127.0.0.1:8765/ym`**:

```python
from yandex_music import Client

# Обычный yandex-music-api начинает отдавать настоящий FLAC + треки без цензуры!
client = Client("y0_ВАШ_ТОКЕН", base_url="http://127.0.0.1:8765/ym").init()
info = client.tracks_download_info("12345678")[0]
print(info.codec, info.bitrate_in_kbps, info.direct, info.download_info_url)
# -> flac 1024 True https://...
```

Как это работает:
- Все стандартные методы (`/account/status`, `/users/...`, `/playlists`, `/albums`, `/search`, `/rotor/...`) проксируются 1-в-1 на `api.music.yandex.net` с тем же `Authorization: OAuth <token>`.
- Запрос **`/ym/tracks/{id}/download-info`** автоматически перехватывается, запрашивается через **`/resources/v2/file-info`** (`transports=raw`, `quality=lossless`, `codecs=flac,flac-mp4,...`) или мультикачественную базу «ЛЮДСКОЕ» и возвращается с `direct: true` и реальным FLAC-потоком!

---

### Способ 2 — Готовый REST API `/v1/*` (для своих приложений: Android, iOS, Web, Desktop, PSP, Kodi)

Запуск сервера:
```bash
cd lyudskoe-api
export YANDEX_MUSIC_TOKEN="y0_ВАШ_ТОКЕН"
python3 -m lyudskoe_api serve --host 0.0.0.0 --port 8765 --preload
```
*(Токен также можно передавать от каждого клиента отдельно в заголовке `Authorization: OAuth <token>`.)*

Полная OpenAPI 3.0 схема: **`GET /openapi.json`**

| Эндпоинт | Назначение |
| --- | --- |
| `GET /health` | Статус сервера и число треков в каталоге |
| `GET /v1/me` | Профиль пользователя и статус подписки Плюс |
| `GET /v1/likes?limit=100&offset=0` | «Мне нравится» с пометками `uncensoredAvailable` / `uncensoredLossless` |
| `GET /v1/playlists` | Плейлисты пользователя + виртуальный плейлист **«ЛЮДСКОЕ»** |
| `GET /v1/playlist/{owner}/{kind}` | Треки плейлиста (для «ЛЮДСКОЕ»: `/v1/playlist/999999001/999999001`) |
| `GET /v1/album/{album_id}` | Треки альбома |
| `GET /v1/wave` | «Моя волна» (`rotor/station/user:onyourwave/tracks`) |
| `GET /v1/search?q=...` | Поиск с пометкой доступности без цензуры |
| `GET /v1/track/{id}/info` | Метаданные трека |
| `GET /v1/track/{id}/stream?quality=lossless&uncensored=1` | Прямой URL потока, кодек (`flac` / `flac-mp4` / `aac-mp4` / `mp3`), реальный битрейт и `r128` |
| `GET /v1/track/{id}/play?quality=lossless&proxy=0` | `302` редирект на CDN (`proxy=1` — байт-в-байт потоковый прокси с `Range`, без перекодирования) |
| `GET /v1/track/{id}/lyrics` | Оригинальные тексты без цензуры (`LRC` / `TEXT` через LRCLIB) |
| `GET /v1/catalog` | Объединённый мультикачественный каталог **schema v2** (FLAC > AAC-MP4 > MP3 320) |

Пример воспроизведения Lossless напрямую в `mpv` / `vlc` / плеере:
```bash
mpv "http://127.0.0.1:8765/v1/track/12345678/play?quality=lossless&proxy=1"
```

---

### Способ 3 — Прямой Python SDK

```python
from lyudskoe_api import LyudskoeClient, Quality

client = LyudskoeClient(token="y0_ВАШ_ТОКЕН")

# 1. Прямой Lossless FLAC-поток (без сжатия)
stream = client.get_track_stream("12345678", quality=Quality.LOSSLESS)
print(stream.codec, stream.bitrate_kbps, stream.is_lossless, stream.url)

# 2. Библиотека пользователя
me = client.get_account_status()
likes = client.get_likes(limit=50)
wave = client.get_wave()

# 3. Байт-в-байт загрузка без перекодирования
saved_path, info = client.download_track("12345678", output_dir="./downloads", quality="lossless")
```

---

### Формат собственного FLAC / мультикачественного каталога (`catalog_v2.json`)

Подключается через `--catalog /path/to/catalog_v2.json` и поддерживается напрямую в Android-моде `UnCensoredManager`:

```json
{
  "schema": 2,
  "tracks": [
    {
      "id": "12345678",
      "title": "Track Title",
      "artist": "Artist",
      "status": "verified",
      "sources": [
        {
          "url": "https://huggingface.co/datasets/.../12345678.flac",
          "codec": "flac",
          "quality": "lossless",
          "bitrate": 1024,
          "verified": true
        },
        {
          "url": "https://raw.githubusercontent.com/.../12345678.mp3",
          "codec": "mp3",
          "quality": "hq",
          "bitrate": 320,
          "verified": true
        }
      ]
    }
  ]
}
```
