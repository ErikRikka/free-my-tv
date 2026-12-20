package io.freemytv;

/** Russian copy for the custom UI. Keys are the existing English copy, as in Spanish.java. */
final class Russian {
    private Russian() {}

    static String count(long n, String one, String few, String many) {
        long last = Math.abs(n % 100);
        String word = last >= 11 && last <= 14 ? many
                : last % 10 == 1 ? one : last % 10 >= 2 && last % 10 <= 4 ? few : many;
        return n + " " + word;
    }

    static String text(String english) {
        switch (english) {
            case "Live TV": return "Телеканалы";
            case "Saved": return "Сохранено";
            case "Likes only steer the TMDB picks.": return "Лайки влияют только на подборку TMDB.";
            case "Couldn't save": return "Не получилось сохранить";
            case "Auto-scroll on": return "Автолистание включено";
            case "Auto-scroll off": return "Автолистание выключено";
            case "Here's what's new.": return "Вот что нового.";
            case "And finally:": return "И напоследок.";
            case "More on that:": return "И ещё по этой теме.";
            case "Next:": return "Дальше.";
            case "Now, %s.": return "Теперь — %s.";
            case "Photo: ": return "Фото: ";
            case "Nothing more to add": return "Больше подробностей нет";
            case "Reading aloud · ⏯ stop": return "Читаю вслух · ⏯ стоп";
            case "OK — details": return "ОК — подробнее";
            case "talked about": return "обсуждают";
            case "useful for the trip": return "важно для поездки";
            case "Nothing new yet": return "Пока ничего нового";
            case "You've read everything": return "Вы всё прочитали";
            case "Next update around %s": return "Следующее обновление около %s";
            case "More like this": return "Больше такого";
            case "Less of this": return "Меньше такого";
            case "Couldn't load details": return "Не получилось загрузить подробности";
            case "Read": return "Читать";
            case "Connecting to Instagram…": return "Подключаюсь к Instagram…";
            case "No connection to Instagram": return "Нет связи с Instagram";
            case "Trying again…": return "Пробую ещё раз…";
            case "Check the internet connection.": return "Проверьте подключение к интернету.";
            case "The VPN is off: Instagram may not open without it.": return "VPN выключен: без него Instagram может не открыться.";
            case "OK  try again     ·     Back  home": return "ОК  ещё раз     ·     Назад  на главный";
            case "Couldn't load video": return "Не получилось загрузить видео";
            case "Couldn't save: are you signed in?": return "Не получилось сохранить: вы вошли в аккаунт?";
            case "Up / Down": return "Вверх / Вниз";
            case "Next or previous reel": return "Следующий или прошлый ролик";
            case "Right": return "Вправо";
            case "Like": return "Лайк";
            case "Hold Right / Left": return "Держать вправо / влево";
            case "×2 forward or back": return "×2 вперёд или назад";
            case "Pause": return "Пауза";
            case "OK twice": return "ОК дважды";
            case "Auto-scroll": return "Автолистание";
            case "Hold OK": return "Держать ОК";
            case "Save": return "Сохранить";
            case "Left": return "Влево";
            case "Show this again": return "Показать подсказку снова";
            case "All Apps": return "Приложения";
            case "Settings": return "Настройки";
            case "Home Settings": return "Главный экран";
            case "TV Settings": return "Настройки ТВ";
            case "HDMI Inputs": return "Входы HDMI";
            case "Inputs": return "Входы";
            case "Shortcuts": return "Ярлыки";
            case "Weather": return "Погода";
            case "No weather data right now.": return "Сейчас нет данных о погоде.";
            case "Sunrise ": return "Восход ";
            case "Sunset ": return "Закат ";
            case "Crypto": return "Криптовалюты";
            case "24h change": return "изменение за 24 ч";
            case "For You": return "Для вас";
            case "← → to move · OK to drop · Back to cancel": return "← → — переместить · OK — оставить · Назад — отмена";
            case "Moving ": return "Перемещение: ";
            case ", position ": return ", место ";
            case "Couldn't open ": return "Не удалось открыть ";
            case "Picture": return "Изображение";
            case "Refresh": return "Обновить";
            case "Refreshing…": return "Обновляю…";
            case "Looking for news…": return "Ищу свежие новости…";
            case "Already looking.": return "Уже ищу.";
            case "Couldn't refresh the news.": return "Не получилось обновить новости.";
            case "Nothing new for now.": return "Пока ничего нового.";
            case "New stories: ": return "Новых новостей: ";
            case "Tonight": return "На вечер";
            case "picked today at ": return "собрано сегодня в ";
            case "picked yesterday at ": return "собрано вчера в ";
            case "picked on ": return "собрано ";
            case "Cringe for tonight": return "Кринж на вечер";
            case "All %d tips": return "Все советы (%d)";
            case "All %d tips  ›": return "Все советы (%d)  ›";
            case "tip only": return "только совет";
            case "Only a tip: look for ": return "Это только совет, поищите ";
            case "Couldn't open it.": return "Не получилось открыть.";
            case "Tonight's picks": return "Подборка на вечер";
            case "Watched": return "Смотрел";
            case "Watched. Here's another one.": return "Отмечено. Вот следующий.";
            case "◀ ▶ stories": return "◀ ▶ новости";
            case "▲ like": return "▲ нравится";
            case "▲ unlike": return "▲ убрать лайк";
            case "▼ dislike": return "▼ не нравится";
            case "▼ undo dislike": return "▼ убрать дизлайк";
            case "⏯ listen": return "⏯ слушать";
            case "⏯ stop": return "⏯ стоп";
            case "Like taken back": return "Лайк снят";
            case "Dislike taken back": return "Дизлайк снят";
            case "Watch": return "Смотреть";
            case "Tomorrow": return "Завтра";
            case "Popular": return "Популярное";
            case "Trending": return "В тренде";
            case "Bookmarked": return "В закладках";
            case "New": return "Новинка";
            case "just now": return "только что";
            case " on ": return " в ";
            case "Sleep timer off": return "Таймер сна выкл.";
            case "Sleep timer off.": return "Таймер сна выключен.";
            case "Sleep in ": return "Сон через ";
            case "The TV will sleep in ": return "ТВ уснёт через ";
            case " min": return " мин";
            case " min.": return " мин.";
            case "Liked: picks will start from it.": return "В любимом: подборки будут строиться от этого.";
            case "Removed from liked.": return "Убрано из любимого.";
            case " of ": return " из ";
            case " of 3": return " из 3";
            case "Dollar": return "Доллар";
            case "Series": return "Сериал";
            case "prices from ": return "котировки за ";
            case "Starting…": return "Запуск…";
            case "Original": return "Заводской";
            case "Home Screen, ": return "Главный экран, ";
            case "Screensaver, preview": return "Заставка, предпросмотр";
            case "no ads, with the new screensaver": return "без рекламы, с новой заставкой";
            case "the TV's factory home screen": return "заводской главный экран телевизора";
            case ". In use": return ". Используется";
            case " of 2": return " из 2";
            case "Your TV's home screen and screensaver": return "Главный экран и заставка телевизора";
            case "Home Screen": return "Главный экран";
            case "Screensaver": return "Заставка";
            case "Preview": return "Предпросмотр";
            case "On the TV: tick “Always allow” and press OK.": return "На телевизоре отметьте «Всегда разрешать» и нажмите OK.";
            case "RECOMMENDATIONS": return "РЕКОМЕНДАЦИИ";
            case "No TMDB key: see the README (config.properties).": return "Нет ключа TMDB: см. README (config.properties).";
            case "Error: ": return "Ошибка: ";
            case "Fetching titles…": return "Загрузка рекомендаций…";
            case "This product uses the TMDB API but is not endorsed or certified by TMDB.": return "Продукт использует API TMDB, но не одобрен и не сертифицирован TMDB.";
            case "COMPARISON": return "СРАВНЕНИЕ";
            case "Home button": return "Кнопка «Домой»";
            case "Free memory": return "Свободная память";
            case "Home screen memory": return "Память главного экрана";
            case "NOTICES": return "УВЕДОМЛЕНИЯ";
            case "None yet.": return "Пока нет.";
            case "No ads, with the new screensaver": return "Без рекламы, с новой заставкой";
            case "The TV's factory home screen": return "Заводской главный экран телевизора";
            case "Switching takes a few seconds; the screen blinks while it measures.": return "Переключение занимает несколько секунд; во время замеров экран мигает.";
            case "now": return "сейчас";
            case "Measuring the original home screen…": return "Замер заводского главного экрана…";
            case "Switching the home screen and screensaver…": return "Переключение главного экрана и заставки…";
            case "Android didn't accept the new home screen": return "Android не принял новый главный экран";
            case "Turning off apps (": return "Отключение приложений (";
            case "Measuring Socks OS…": return "Замер Socks OS…";
            case "Couldn't turn on Socks OS: ": return "Не удалось включить Socks OS: ";
            case "Turning the apps back on…": return "Включение приложений…";
            case "Turning apps back on (": return "Включение приложений (";
            case "Restoring the original home screen…": return "Восстановление заводского главного экрана…";
            case "Original mode: the factory home screen, screensaver and apps are back.": return "Заводской режим: восстановлены главный экран, заставка и приложения.";
            case "the original home screen": return "заводской главный экран";
            case "Original mode, but I couldn't turn back on: ": return "Заводской режим, но не удалось включить: ";
            case "Couldn't go back to the original: ": return "Не удалось восстановить заводской режим: ";
            case "Socks OS's home screen crashed 3 times in a row; I switched back to the original one.": return "Главный экран Socks OS аварийно завершился 3 раза подряд; восстановлен заводской главный экран.";
            case "the home screen": return "главный экран";
            case "the screensaver": return "заставка";
            case "Couldn't check Socks OS: ": return "Не удалось проверить Socks OS: ";
            case "The TV update turned back on ": return "После обновления телевизора снова включены: ";
            case "Turned off what was missing: ": return "Дополнительно отключены: ";
            case "The TV was updated; Socks OS is still on.": return "Телевизор обновлён; Socks OS по-прежнему включён.";
            case "Connecting…": return "Подключение…";
            case "Accept “Allow USB debugging?” on the TV (tick “Always allow”).": return "На телевизоре разрешите отладку по USB и отметьте «Всегда разрешать».";
            case "Language": return "Язык";
            case "Temperature": return "Температура";
            case "Theme": return "Тема";
            case "Automatic": return "Автоматически";
            case "Light": return "Светлая";
            case "Dark": return "Тёмная";
            case "Weather widget": return "Виджет погоды";
            // What TalkBack reads on the drawer's weather card (#47)
            case ". High ": return ". Максимум ";
            case ", low ": return ", минимум ";
            case " Next hours: ": return " Ближайшие часы: ";
            case " Sunrise ": return " Восход ";
            case " Sunset ": return " Закат ";
            case "City": return "Город";
            case "Searching…": return "Поиск…";
            case "Type the city's name": return "Введите название города";
            case "Search": return "Найти";
            case "Cancel": return "Отмена";
            case "No city with that name.": return "Город с таким названием не найден.";
            case "Couldn't search now: ": return "Не удалось выполнить поиск: ";
            case "Quotes widget": return "Виджет котировок";
            case "Fireplace": return "Камин";
            case "Voice assistant": return "Голосовой помощник";
            case "Live": return "В реальном времени";
            case "Turns": return "По очереди";
            case "No apps found.": return "Приложения не найдены.";
            case "Shelf is full": return "Избранное заполнено";
            case "On": return "Вкл.";
            case "Off": return "Выкл.";
            case "Shelf": return "Избранные приложения";
            case "on the shelf, place ": return "в избранном, позиция ";
            case "not on the shelf": return "не в избранном";
            case "Remote Buttons": return "Кнопки пульта";
            case "Netflix button": return "Кнопка Netflix";
            case "YouTube button": return "Кнопка YouTube";
            case "Prime Video button": return "Кнопка Prime Video";
            case "TCL Channel button": return "Кнопка TCL Channel";
            case "Nothing": return "Ничего";
            case "Not installed": return "Не установлено";
            case ", selected": return ", выбрано";
            case "OK or the arrows change the value.": return "Нажмите OK или стрелки, чтобы изменить значение.";
            case "OK picks, Back cancels.": return "OK — выбрать, «Назад» — отменить.";
            case "Disney and Globoplay: the TV itself controls those buttons.": return "Кнопками Disney и Globoplay управляет сам телевизор.";
            case "YouTube, Prime Video and Google Play: the TV itself controls those buttons.": return "Кнопками YouTube, Prime Video и Google Play управляет сам телевизор.";
            case "These are the TCL remote's buttons: on this TV, the buttons work as they always did.": return "Это кнопки пульта TCL: на этом телевизоре они работают как прежде.";
            case "Explore": return "Обзор";
            case "Movies": return "Фильмы";
            case "Shows": return "Сериалы";
            case "Clear": return "Ясно";
            case "Mostly Sunny": return "Малооблачно";
            case "Mostly Clear": return "Малооблачно";
            case "Partly Cloudy": return "Переменная облачность";
            case "Cloudy": return "Облачно";
            case "Fog": return "Туман";
            case "Drizzle": return "Морось";
            case "Heavy Rain": return "Сильный дождь";
            case "Snow": return "Снег";
            case "Thunderstorms": return "Гроза";
            case "Rain": return "Дождь";
            case "On · ": return "В избранном · ";
            case "THIS MORNING": return "ЭТИМ УТРОМ";
            case "THIS AFTERNOON": return "СЕГОДНЯ ДНЁМ";
            case "TONIGHT": return "СЕГОДНЯ ВЕЧЕРОМ";
            case "Action & Adventure": return "Боевик и приключения";
            case "Sci-Fi & Fantasy": return "Фантастика и фэнтези";
            case "War & Politics": return "Война и политика";
            case "Kids": return "Для детей";
            case "News": return "Новости";
            case "Soap": return "Мыльная опера";
            case "Talk": return "Ток-шоу";
            case "": return "";
            case "SELECTED": return "ВЫБРАНО";
            case "Continuous voice conversation via Gemini Live. Turns replies after a pause; Off disables the mic.": return "Непрерывный голосовой диалог через Gemini Live. «По очереди» отвечает после паузы, «Выкл.» отключает микрофон.";
            case "Plays a quiet fireplace loop after 5 minutes idle on the home screen.": return "Тихий звук камина через 5 минут простоя на главном экране.";
            case "Shows or hides the News tile on the dock and pauses automatic refresh.": return "Показывает или скрывает плитку новостей в доке и приостанавливает их обновление.";
            case "Shows tonight's movie picks and the cringe feed in the bottom drawer.": return "Показывает вечернюю подборку фильмов и ленту кринжа в нижнем меню.";
            case "Use OK or the left and right arrows to change this option.": return "Нажмите OK или стрелки влево и вправо, чтобы изменить значение.";
            case "Safely switch between Socks OS and the TV's factory home screen.": return "Безопасное переключение между Socks OS и заводским главным экраном ТВ.";
            case "Open a full-screen preview of the screensaver with clock and weather.": return "Полноэкранный предпросмотр заставки с часами и погодой.";
            case "Language, theme, weather, quotes, news, fireplace, and voice assistant mode.": return "Язык, тема, погода, котировки, новости, камин и режим голосового помощника.";
            case "Choose which apps sit on the bottom dock and reorder them.": return "Выбор приложений для нижнего дока и изменение их порядка.";
            case "Choose which apps open from the remote's dedicated app buttons.": return "Выбор приложений для отдельных кнопок пульта.";
            case "Open the system's native Android TV settings.": return "Открывает системные настройки Android TV.";
            case "Switching uses the TV's local ADB and can be reverted at any time.": return "Переключение использует локальный ADB телевизора и обратимо в любой момент.";
            case "OK adds or removes an app from the dock. Left and right move it.": return "OK добавляет или убирает приложение из дока. Влево и вправо меняют порядок.";
            case "Pick which app launches when you press each physical remote button.": return "Выберите приложение, которое откроет каждая физическая кнопка пульта.";
            case "Socks OS's home screen ran into a problem.\nGoing back to the TV's original home screen…": return "Ошибка главного экрана Socks OS.\nВозвращаемся к заводскому главному экрану…";
            case "debugging is off on the TV (port 5555 closed)": return "отладка на телевизоре выключена (порт 5555 закрыт)";
            case "debugging permission wasn't accepted on the TV": return "на телевизоре не разрешена отладка";
            case "the TV's ADB didn't respond": return "ADB телевизора не ответил";
            case "the TV asked for TLS (wireless debugging); use USB debugging": return "телевизор запросил TLS (беспроводная отладка); используйте отладку по USB";
            case "unexpected reply from ADB": return "неожиданный ответ ADB";
            case "the TV rejected the app's key": return "телевизор отклонил ключ приложения";
            case "ADB refused the command": return "ADB отклонил команду";
            case "invalid ADB message": return "некорректное сообщение ADB";
            case "ADB message too large": return "слишком большое сообщение ADB";
            case "the TV's first setup saved the Wi-Fi, and turning it off would erase those networks. "
                    + "In Settings → Network & Internet, forget the network and connect again (networks out of range don't "
                    + "show there: Claude Code can remove them from your computer), then try once more.":
                return "Сети Wi-Fi сохранены приложением первоначальной настройки телевизора. Его отключение удалит эти сети. "
                        + "В разделе «Настройки → Сеть и Интернет» забудьте сеть и подключитесь заново, затем повторите попытку. "
                        + "Недоступные сети там не отображаются: Claude Code может удалить их с компьютера.";
            default:
                // Notices are saved in the language in use when they were generated.
                String[] prefixes = {"Couldn't check Socks OS: ", "Couldn't turn on Socks OS: ",
                        "Couldn't go back to the original: ", "Original mode, but I couldn't turn back on: "};
                for (String p : prefixes) if (english.startsWith(p)) return text(p) + text(english.substring(p.length()));
                String shelfPrefix = "OK adds or removes (up to ";
                String shelfSuffix = "). ← → change the order.";
                if (english.startsWith(shelfPrefix) && english.endsWith(shelfSuffix)) {
                    String n = english.substring(shelfPrefix.length(), english.length() - shelfSuffix.length());
                    return "OK — добавить или убрать (до " + n + "). ← → — изменить порядок.";
                }
                String prefix = "Socks OS is on: new home screen and screensaver, ";
                if (english.startsWith(prefix) && english.endsWith(" apps turned off.")) {
                    String n = english.substring(prefix.length(), english.length() - " apps turned off.".length());
                    return "Socks OS включён: новый главный экран и заставка; отключено приложений: " + n + ".";
                }
                if (english.startsWith("On · ") && english.endsWith(" titles from the TV's apps, 3 new ones every hour.")) {
                    String n = english.substring(5, english.length() - " titles from the TV's apps, 3 new ones every hour.".length());
                    return "Вкл. · Рекомендаций из приложений телевизора: " + n + "; 3 новых каждый час.";
                }
                if (english.endsWith(" min ago")) return english.substring(0, english.length() - 8) + " мин назад";
                if (english.endsWith(" h ago")) return english.substring(0, english.length() - 6) + " ч назад";
                if (english.endsWith(" days ago")) {
                    try { return count(Long.parseLong(english.substring(0, english.length() - 9)), "день", "дня", "дней") + " назад"; }
                    catch (NumberFormatException ignored) { return english; }
                }
                return english;
        }
    }
}
