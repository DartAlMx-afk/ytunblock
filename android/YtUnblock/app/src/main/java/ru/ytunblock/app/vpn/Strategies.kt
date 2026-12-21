package ru.ytunblock.app.vpn

/** ciadpi (byedpi) command line presets. */
data class Strategy(
    val id: String,
    val title: String,
    val subtitle: String,
    val args: List<String>,
)

object Strategies {
    val all: List<Strategy> = listOf(
        Strategy(
            id = "off",
            title = "Без обхода",
            subtitle = "Прямое подключение, без вмешательства в трафик",
            args = emptyList(),
        ),
        Strategy(
            id = "split",
            title = "Split SNI",
            subtitle = "Делит первый пакет — простой и быстрый вариант",
            args = listOf("-s", "1+sm"),
        ),
        Strategy(
            id = "disorder",
            title = "Disorder",
            subtitle = "Переставляет пакеты — обычно лучший выбор для YouTube",
            args = listOf("-d", "1", "-A", "torst", "-r", "1+s"),
        ),
        Strategy(
            id = "fake",
            title = "Fake + TTL",
            subtitle = "Отправляет пакет-обманку с коротким временем жизни",
            args = listOf("-f", "-1", "-t", "8", "-n", "www.google.com"),
        ),
        Strategy(
            id = "oob",
            title = "OOB split",
            subtitle = "Выносит байт за пределы потока",
            args = listOf("-o", "1+sm", "-e", "a"),
        ),
    )

    val default: Strategy get() = all.first { it.id == "disorder" }

    fun byId(id: String?): Strategy = all.firstOrNull { it.id == id } ?: default
}
