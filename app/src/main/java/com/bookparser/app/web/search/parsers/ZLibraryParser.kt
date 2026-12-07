package com.bookparser.app.web.search.parsers

import com.bookparser.app.AppLogger
import com.bookparser.app.web.search.BookFormat
import com.bookparser.app.web.search.DohHttpClient
import com.bookparser.app.web.search.SearchOutcome
import com.bookparser.app.web.search.SearchResult
import com.bookparser.app.web.search.SiteParser
import com.bookparser.app.web.search.WebViewSearcher
import org.jsoup.Jsoup

class ZLibraryParser : SiteParser {

    companion object {
        private const val TAG = "ZLIB"
        private val FALLBACK_DOMAINS = listOf(
            "z-lib.fm",
            "ru.z-lib.fm",
            "z-lib.org",
            "z-library.sk",
            "z-lib.is"
        )

        internal fun isNoResultsPage(html: String): Boolean {
            val text = Jsoup.parse(html).text()
            return text.contains("On your request nothing has been found", ignoreCase = true) ||
                text.contains("По вашему запросу ничего не найдено", ignoreCase = true) ||
                text.contains("По вашему запиту нічого не знайдено", ignoreCase = true)
        }
    }

    override suspend fun search(query: String, domain: String, doh: DohHttpClient): SearchOutcome {
        val cleanDomain = domain.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
        // z-lib.fm стабильно отвечает, тогда как региональное ru-зеркало часто висит
        // до сетевого тайм-аута. Сначала используем основное зеркало, затем настройку
        // пользователя и остальные запасные адреса.
        val domainsToTry = mutableListOf("z-lib.fm")
        if (cleanDomain.isNotEmpty() && !domainsToTry.contains(cleanDomain)) domainsToTry.add(cleanDomain)
        FALLBACK_DOMAINS.forEach { if (!domainsToTry.contains(it)) domainsToTry.add(it) }

        val wv = WebViewSearcher.get()

        for (d in domainsToTry) {
            val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")
            val searchUrl = "https://$d/s/$encodedQuery"
            AppLogger.i(TAG, "WebView search URL: $searchUrl")

            val html = wv.fetchHtml(searchUrl, waitForStableMs = 5000, timeoutMs = 15000)
            if (html == null) {
                AppLogger.i(TAG, "Domain $d returned null, trying next")
                continue
            }

            AppLogger.i(TAG, "HTML length from $d: ${html.length}")

            if (html.length < 2000) {
                AppLogger.i(TAG, "HTML too small (${html.length}), trying next")
                continue
            }

            // Страница пустой выдачи содержит служебный скрытый z-bookcard. Его нельзя
            // считать книгой: ссылка временная и при открытии возвращает на поиск.
            if (isNoResultsPage(html)) {
                AppLogger.i(TAG, "Domain $d explicitly reported no results")
                return SearchOutcome.Empty
            }

            val results = parseHtml(html, d)
            if (results.isNotEmpty()) {
                return SearchOutcome.Success(results)
            }
        }

        return SearchOutcome.Empty
    }

    private fun cleanHref(raw: String): String {
        return raw.replace("\\\"", "").replace("\"", "").trim()
    }

    private fun cleanTitle(raw: String): String {
        return raw.replace("%20", " ").replace(Regex("\\s+"), " ").trim()
    }

    private fun parseHtml(html: String, usedDomain: String): List<SearchResult> {
        val results = mutableListOf<SearchResult>()
        val seen = mutableSetOf<String>()
        val doc = Jsoup.parse(html)

        val bookcards = doc.select("z-bookcard")
        AppLogger.i(TAG, "Found ${bookcards.size} z-bookcard elements")

        for (el in bookcards) {
            val href = cleanHref(el.attr("href"))
            if (href.isEmpty()) continue

            val fullUrl = if (href.startsWith("http")) href else "https://$usedDomain$href"
            if (seen.contains(fullUrl)) continue
            seen.add(fullUrl)

            val title = cleanTitle(el.select("[slot=title]").text())
                .ifEmpty { cleanTitle(el.select("div").first()?.text() ?: "") }
            if (title.length < 2) continue

            val author = el.select("[slot=author]").text().trim()
                .replace(";", ",")

            val downloadPath = cleanHref(el.attr("download"))
            val formats = mutableListOf<BookFormat>()
            if (downloadPath.isNotEmpty()) {
                val dlUrl = if (downloadPath.startsWith("http")) downloadPath else "https://$usedDomain$downloadPath"
                formats.add(BookFormat("Скачать", dlUrl, isDownload = true))
            }
            formats.add(BookFormat("Страница", fullUrl, isDownload = false))

            results.add(SearchResult(
                title = title,
                author = author,
                pageUrl = fullUrl,
                formats = formats
            ))

            if (results.size >= 30) break
        }

        if (results.isEmpty()) {
            val regex = Regex(
                """<z-bookcard\s[^>]*?href="([^"]*)"[^>]*?>[\s\S]*?<div\s+slot="title">([\s\S]*?)<\/div>[\s\S]*?<div\s+slot="author">([\s\S]*?)<\/div>[\s\S]*?<\/z-bookcard>""",
                RegexOption.IGNORE_CASE
            )
            for (match in regex.findAll(html)) {
                val (href, title, author) = match.destructured
                val cleanTitle = cleanTitle(title)
                if (cleanTitle.length < 2) continue

                val cleanHref = cleanHref(href)
                val fullUrl = if (cleanHref.startsWith("http")) cleanHref else "https://$usedDomain$cleanHref"
                if (seen.contains(fullUrl)) continue
                seen.add(fullUrl)

                val formats = mutableListOf<BookFormat>()
                formats.add(BookFormat("Страница", fullUrl, isDownload = false))

                results.add(SearchResult(
                    title = cleanTitle,
                    author = author.trim().replace(";", ","),
                    pageUrl = fullUrl,
                    formats = formats
                ))

                if (results.size >= 30) break
            }
        }

        if (results.isEmpty()) {
            val cards = doc.select(".book-card, .book-item, article, a[href*=/book/]")
            for (el in cards) {
                val a = el.selectFirst("a[href]") ?: continue
                val href = cleanHref(a.attr("href"))
                if (href.isEmpty()) continue
                val fullUrl = if (href.startsWith("http")) href else "https://$usedDomain$href"
                if (seen.contains(fullUrl)) continue
                seen.add(fullUrl)

                val title = (el.selectFirst("h3, h2, [class*=title]") ?: a).text().trim()
                if (title.length < 2) continue

                val authorEl = el.selectFirst(".authors, .author, [class*=author]")
                val author = authorEl?.text()?.trim() ?: ""

                results.add(SearchResult(
                    title = title,
                    author = author,
                    pageUrl = fullUrl,
                    formats = listOf(BookFormat("Открыть", fullUrl, isDownload = false))
                ))

                if (results.size >= 30) break
            }
        }

        return results
    }
}
