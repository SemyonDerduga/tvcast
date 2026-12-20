# tvcast против AirPlay и платных аналогов

[← назад к README](../README.md)

Здесь подробно: что производители обещают, что намеряли независимые люди и что получилось у нас. Каждая цифра со ссылкой на источник, а где источник слабый, это сказано прямо.

## Сначала о том, как сравнивать честно

Задержку меряют двумя разными способами, и цифры из них нельзя складывать в одну таблицу без пояснений.

- **«От стекла до стекла».** На обоих экранах один и тот же секундомер, их фотографируют вместе и вычитают показания. Сюда входит всё: захват, сжатие, сеть, декодер, ожидание обновления экрана и обработка картинки в телевизоре. Так меряют почти все тесты конкурентов ниже.
- **«До готового кадра».** Так меряет tvcast: от захвата на Маке до момента, когда декодер телевизора отдал кадр. Сюда не входит ожидание обновления экрана (в среднем около 8 мс при 60 Гц) и обработка картинки самим телевизором (в режиме «Игра» обычно 10–20 мс, без него больше).

Поэтому для честного сравнения ниже стоят обе цифры: **измеренные 27 мс до готового кадра** и **оценка полного пути ≈ 45–55 мс** с включённым режимом «Игра». Сквозной замер камерой мы пока не делали; когда сделаем, цифра здесь заменится измеренной.

## Сводная таблица

| Решение | Что нужно купить | Заявлено | Намерено | Mac → обычный ТВ |
|---|---|---|---|---|
| **tvcast** | ничего | ~27 мс до кадра | **26–29 мс до кадра** под анимацией, 20–24 мс в обычной работе; полный путь ≈ 45–55 мс (оценка) | ✅ любой Android-ТВ |
| AirPlay (повтор экрана) | Apple TV 4K, **$129–299**, или ТВ с AirPlay | Apple цифр не публикует | **~100–200 мс**, у Apple TV 4K 100–150 мс в одном замере камерой [¹](#src1)[²](#src2) | только через Apple TV или ТВ с AirPlay |
| Chromecast / Google Cast | Google TV Streamer, **$149.99** | цифр нет | **~260 мс** в замере камерой (2014) [³](#src3); ~650 мс для Google Cast у приёмника AirServer по данным Airtame [⁴](#src4) | только вкладка Chrome или весь экран через Chrome |
| Miracast | ТВ с Miracast | цифр нет | **~400 мс** в базовой системе по научной работе MobiSys 2015 [⁵](#src5); только приёмник ТВ: до 68 мс [⁶](#src6) | Мак Miracast не умеет |
| Duet Display (второй экран) | $19.99 + Duet Air **$5.99/мес** | «zero lag», то есть без задержки [⁷](#src7) | **95 мс** по USB, **108 мс** по Wi-Fi (замер конкурента, 2018) [⁸](#src8) | только на планшет или компьютер |
| Luna Display (второй экран) | адаптер **$89.99** | 16–32 мс по Wi-Fi [⁹](#src9) | 11 мс по USB, 22 мс по Wi-Fi (замер самого производителя, 2018) [⁸](#src8) | только на iPad или Мак |
| Air Display 3 | $9.99 | цифр нет | 53 мс по USB, **131 мс** по Wi-Fi (замер конкурента, 2018) [⁸](#src8) | только на планшет или компьютер |
| Reflector 4 (приёмник AirPlay/Cast на компьютере) | **$19.99** | «без мешающей задержки» [¹⁰](#src10) | независимых замеров нет | приёмник на компьютере, не на ТВ |
| AirScreen и похожие приёмники AirPlay для Android TV | бесплатно с рекламой, есть платные функции | «без задержки» [¹¹](#src11) | независимых замеров нет | ✅, но через протокол AirPlay с его буферами |

## Что из этого следует

**Против AirPlay.** AirPlay в замерах даёт 100–200 мс от стекла до стекла. Наша оценка полного пути ≈ 45–55 мс, то есть примерно **в 2–4 раза быстрее**, и не нужно покупать Apple TV за $129–299. Это оценка, а не встречный замер на одном стенде, и мы её так и подаём.

**Против Chromecast и Miracast.** У них сотни миллисекунд: курсор заметно «плывёт» за мышью. tvcast быстрее примерно **на порядок**. Кроме того, Мак не умеет Miracast вовсе, а Chromecast показывает экран Мака только через Chrome.

**Против приложений «второй экран» (Duet, Air Display).** Это другой сценарий: экран на планшет, а не на телевизор. Но и там их измеренные 95–131 мс в 3–4 раза больше наших.

**Где нас догоняют.** Luna Display даёт сопоставимые 11–22 мс, но это адаптер за $89.99, и показывает он только на iPad или Мак, а не на телевизор.

**Где мы честно уступаем.**
- AirPlay шифрует поток, tvcast нет: только для домашней сети.
- AirPlay работает с любым приложением Apple и показывает защищённое видео на Apple TV. tvcast захватывает экран, и защищённое видео macOS может показывать чёрным.
- tvcast проверен на одном телевизоре. AirPlay и Chromecast проверены на миллионах устройств.

## Источники

1. <a id="src1"></a>Гайд 1001TVs, «How to Play Mobile Games on TV with Low Latency (2026)»: оценка 100–200 мс для AirPlay на Apple TV, без методики. https://www.1001tvs.com/how-to-play-mobile-games-on-tv-with-low-latency-2026-guide/
2. <a id="src2"></a>moonlight-stream/moonlight-ios, issue #643: замер камерой с секундомером, 100–150 мс на Apple TV 4K (путь Moonlight, а не повтор экрана с Мака). https://github.com/moonlight-stream/moonlight-ios/issues/643
3. <a id="src3"></a>Android Police, 2014: замер Chromecast фотографией двух секундомеров, пример ~260 мс. https://www.androidpolice.com/2014/07/11/this-one-simple-trick-calculating-your-chromecast-screen-casting-latency-is-as-easy-as-pulling-out-your-camera/
4. <a id="src4"></a>Airtame Help Center: Google Cast через AirServer около 650 мс при хорошей сети. https://help.airtame.com/hc/en-us/articles/5131229897117
5. <a id="src5"></a>C. Zhang, X. Zhang, «Energy Efficient WiFi Display», MobiSys 2015: 400 мс у базовой системы Miracast. https://xyzhang.ucsd.edu/papers/CZhang_MobiSys15_Miracast.pdf
6. <a id="src6"></a>Патент US 9497506, «Input lag estimation for Wi-Fi display sinks»: задержка приёмника до 68 мс. https://image-ppubs.uspto.gov/dirsearch-public/print/downloadPdf/9497506
7. <a id="src7"></a>Duet Display в App Store. https://apps.apple.com/app/id935754064
8. <a id="src8"></a>Astropad, «Expected Latency in Luna Display», 5 ноября 2018: 50 снимков на приложение, секундомер AnyDesk на обоих экранах. Замер вёл производитель Luna, то есть конкурент Duet и Air Display. https://astropad.com/blog/comparing-latency-luna-display/
9. <a id="src9"></a>Страница Luna Display в магазине Astropad. https://shop.astropad.com/collections/all/products/luna-display
10. <a id="src10"></a>Анонс Reflector 4 и его цена. https://blog.airsquirrels.com/introducing-new-reflector-4-most-powerful-screen-mirroring-streaming-receiver-yet , https://www.g2.com/products/airserver/pricing
11. <a id="src11"></a>AirScreen в App Store. https://apps.apple.com/app/id1632938344

Цены на устройства: Apple TV 4K (2026) и Google TV Streamer, https://www.techrepublic.com/article/news-apple-tv-4k-2026-vs-google-tv-streamer/ , https://www.digitaltrends.com/home-theater/google-tv-streamer-gets-a-50-price-hike-after-apple-and-amazon-raise-their-streaming-device-prices/ . Цены указаны в долларах США на декабрь 2026 года и могут меняться.
