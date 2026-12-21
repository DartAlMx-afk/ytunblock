package ru.ytunblock.app.net

/**
 * Тестовые данные для проверки интерфейса без доступа к YouTube.
 * Включаются переключателем в настройках или запуском
 * `adb shell am start -n ru.ytunblock.app/.MainActivity --ez demo true`.
 */
object DemoData {

    private data class Demo(
        val id: String,
        val title: String,
        val channel: String,
        val channelId: String,
        val duration: String,
        val views: String,
        val published: String,
    )

    private val channelNames = listOf(
        "Простая наука",
        "Музыка рядом",
        "Технообзор",
        "Документальное кино",
        "Кухня на каждый день",
    )

    private val page1 = listOf(
        Demo("dQw4w9WgXcQ", "Как устроен звук: от колебаний воздуха до колонки", "Простая наука", "UCdemo0001", "14:32", "1,2 млн просмотров", "3 дня назад"),
        Demo("jNQXAC9IVRw", "Первое видео в истории YouTube — что в нём на самом деле", "Документальное кино", "UCdemo0002", "8:07", "842 тыс. просмотров", "неделю назад"),
        Demo("9bZkp7q19f0", "Ритм, который невозможно забыть: разбор популярного мотива", "Музыка рядом", "UCdemo0003", "4:12", "3,4 млн просмотров", "2 недели назад"),
        Demo("kJQP7kiw5Fk", "Летний плейлист для дороги: 10 треков подряд", "Музыка рядом", "UCdemo0003", "32:18", "975 тыс. просмотров", "месяц назад"),
        Demo("RgKAFK5djSk", "Почему старые клипы смотрятся иначе — свет и плёнка", "Документальное кино", "UCdemo0002", "11:45", "220 тыс. просмотров", "5 дней назад"),
        Demo("OPf0YbXqDm0", "Грув на кухне: готовим ужин под ритмичную музыку", "Кухня на каждый день", "UCdemo0005", "18:03", "64 тыс. просмотров", "вчера"),
        Demo("fJ9rUzIMcZQ", "Большая сцена: как снимают концертные видео", "Технообзор", "UCdemo0004", "21:56", "1,1 млн просмотров", "6 дней назад"),
        Demo("CevxZvSJLk8", "Свет и цвет в кадре: практический разбор", "Технообзор", "UCdemo0004", "9:24", "138 тыс. просмотров", "4 дня назад"),
        Demo("hT_nvWreIhg", "Пять упражнений для спины дома — без оборудования", "Простая наука", "UCdemo0001", "12:40", "507 тыс. просмотров", "неделю назад"),
        Demo("YQHsXMglC9A", "Тихий вечер: подборка спокойных песен", "Музыка рядом", "UCdemo0003", "48:11", "2,2 млн просмотров", "3 недели назад"),
    )

    private val page2 = listOf(
        Demo("60ItHLz5WEA", "Городские огни: ночная съёмка на телефон", "Технообзор", "UCdemo0004", "7:38", "91 тыс. просмотров", "2 дня назад"),
        Demo("2Vv-BfVoq4g", "Простая акустика: как записать гитару дома", "Музыка рядом", "UCdemo0003", "15:22", "310 тыс. просмотров", "9 дней назад"),
        Demo("M7lc1UVf-VE", "Что происходит внутри динамика — эксперимент", "Простая наука", "UCdemo0001", "10:15", "77 тыс. просмотров", "5 дней назад"),
        Demo("aqz-KE-bpKQ", "Большой документальный фильм о тишине", "Документальное кино", "UCdemo0002", "52:44", "1,8 млн просмотров", "месяц назад"),
        Demo("JGwWNGJdvx8", "Танцевальная разминка на 15 минут", "Кухня на каждый день", "UCdemo0005", "16:09", "125 тыс. просмотров", "неделю назад"),
        Demo("K0HSD_i2DvA", "Подборка лучших моментов сезона", "Технообзор", "UCdemo0004", "25:31", "443 тыс. просмотров", "4 недели назад"),
    )

    fun homePage(page: Int): List<YtVideo> = (if (page <= 1) page1 else page2).map { it.toVideo() }

    fun homeContinuation(page: Int): String? = if (page <= 1) "demo:home:2" else null

    fun searchPage(query: String, page: Int): List<YtVideo> {
        val source = if (page <= 1) page1.take(6) else page2.take(4)
        return source.mapIndexed { index, demo ->
            demo.toVideo().copy(
                title = "«$query»: ${listOf(
                    "обзор и главное за 10 минут",
                    "разбор для начинающих",
                    "что нужно знать перед просмотром",
                    "подборка лучших моментов",
                )[index % 4]}",
                viewsText = demo.views,
            )
        }
    }

    fun searchContinuation(page: Int): String? = if (page <= 1) "demo:search:2" else null

    fun channel(id: String): YtChannel {
        val demo = page1.firstOrNull { it.channelId == id }
        return YtChannel(id = id, title = demo?.channel ?: "Канал YouTube")
    }

    fun channelPage(id: String, page: Int): List<YtVideo> {
        val first = page1.filter { it.channelId == id }
        val second = page2.filter { it.channelId == id }
        val source = when {
            page <= 1 && first.isNotEmpty() -> first
            page <= 1 -> page1.take(4)
            second.isNotEmpty() -> second
            else -> emptyList()
        }
        return source.map { it.toVideo() }
    }

    fun channelContinuation(id: String, page: Int): String? {
        val more = page1.any { it.channelId == id } && page2.any { it.channelId == id }
        return if (page <= 1 && more) "demo:channel:$id:2" else null
    }

    // ------------------------------------------------------------ библиотека

    /** Вкладки «Библиотеки»: подписки, история, плейлисты. */
    fun libraryPage(kind: String, page: Int): List<YtVideo> {
        val source = when (kind) {
            "history" -> if (page <= 1) page1.reversed() else page2.reversed()
            "subscriptions" -> if (page <= 1) page1.filterIndexed { index, _ -> index % 2 == 0 } else page2
            else -> if (page <= 1) page1 else page2
        }
        return source.map { it.toVideo() }
    }

    fun libraryContinuation(kind: String, page: Int): String? =
        if (page <= 1) "demo:$kind:2" else null

    fun playlists(): List<YtPlaylist> = listOf(
        YtPlaylist("PLdemo0001", "Спокойные вечера", "12 видео · обновлён вчера"),
        YtPlaylist("PLdemo0002", "Технообзоры 2026", "24 видео · обновлён 3 дня назад"),
        YtPlaylist("PLdemo0003", "Документальное кино", "8 видео · обновлён на прошлой неделе"),
        YtPlaylist("PLdemo0004", "Музыка в дорогу", "31 видео · обновлён месяц назад"),
        YtPlaylist("PLdemo0005", "Кухня: быстрые ужины", "17 видео · обновлён 2 недели назад"),
    )

    fun comments(videoId: String, page: Int): List<YtComment> {
        val first = listOf(
            YtComment("c1", "@Простая наука", "Отличный разбор, наконец-то понятно объяснили про фазы.", "2 дня назад", "128"),
            YtComment("c2", "@Мария К.", "Пересматриваю уже третий раз. Спасибо за монтаж!", "3 дня назад", "64"),
            YtComment("c3", "@techno_ru", "А будет продолжение про колонки и комнату?", "5 дней назад", "21"),
            YtComment("c4", "@Илья", "На 4:12 очень наглядно показано, как меняется волна.", "неделю назад", "9"),
            YtComment("c5", "@Ольга П.", "Сохранила в плейлист, покажу детям.", "неделю назад"),
            YtComment("c6", "@audio_guy", "Микрофон на записи явно получше телефона, слышно разницу.", "2 недели назад", "3"),
        )
        val second = listOf(
            YtComment("c7", "@Дмитрий", "Согласен с предыдущим комментарием — звук чистый.", "3 недели назад"),
            YtComment("c8", "@Катя", "Подписалась, жду новые выпуски.", "месяц назад", "12"),
            YtComment("c9", "@Никита", "Можно ссылку на программу, которой пользовались?", "месяц назад", "5"),
        )
        return if (page <= 1) first else second
    }

    fun commentsContinuation(page: Int): String? = if (page <= 1) "demo:comments:2" else null

    fun demoReaction(videoId: String): Pair<Boolean, Boolean> = false to false

    fun demoComment(videoId: String, text: String): YtComment =
        YtComment("demo-user-$videoId", "@Вы", text, "только что")

    private fun Demo.toVideo() = YtVideo(
        videoId = id,
        title = title,
        channelTitle = channel,
        channelId = channelId,
        durationText = duration,
        viewsText = views,
        publishedText = published,
    )
}
