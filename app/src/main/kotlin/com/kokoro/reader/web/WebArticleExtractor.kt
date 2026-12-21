package com.kokoro.reader.web

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.SourceAnchor
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.net.URI

enum class ExtractionQuality {
    GOOD,
    LOW_CONTENT,
    LINK_HEAVY,
    JS_PLACEHOLDER,
    PAYWALL_OR_LOGIN,
    ABSTRACT_ONLY
}

data class ExtractedWebArticle(
    val title: String,
    val author: String?,
    val websiteName: String?,
    val publicationDate: String?,
    val canonicalUrl: String?,
    val sourceUrl: String,
    val blocks: List<DocumentBlock>,
    val plainText: String,
    val isAcademicPaper: Boolean,
    val quality: ExtractionQuality,
    val qualityMessage: String?,
    val coverCandidates: List<String>
)

/**
 * Pure JVM structured HTML article & academic paper extractor powered by jsoup.
 * - Never calls document.body().text() as a final extraction strategy.
 * - Includes a dedicated LaTeXML arXiv HTML extractor preserving section hierarchy,
 *   captions, academic notation, and deduplicated MathML representations.
 * - Scores general web pages using semantic containers, paragraph density, punctuation,
 *   and inverse link density while removing boilerplate chrome.
 */
object WebArticleExtractor {

    private val NOISE_SELECTORS = listOf(
        "script", "style", "noscript", "svg", "iframe", "canvas", "form",
        "nav", "footer", "aside", "button",
        "[role=navigation]", "[role=banner]", "[role=contentinfo]",
        "[role=complementary]", "[role=dialog]", "[aria-hidden=true]"
    ).joinToString(",")

    private val NOISE_CLASS_ID_REGEX = Regex(
        """(?i)(?:^|[\s_\-])(nav|navbar|sidebar|footer|header|menu|breadcrumb|cookie|consent|gdpr|banner|ad|ads|advert|promo|newsletter|subscribe|subscription|paywall|login|signin|signup|social|share|sharing|comment|comments|related|recommended|carousel|popover|modal|tooltip|floating|widget|toolbar)(?:$|[\s_\-])"""
    )

    private val JS_PLACEHOLDER_REGEX = Regex(
        """(?i)(enable javascript|requires javascript|javascript is required|javascript is disabled|turn on javascript|please enable js|you need to enable javascript)"""
    )

    private val LOGIN_WALL_REGEX = Regex(
        """(?i)(sign in to continue|log in to continue|subscribe to continue reading|create a free account to read|members-only story|unlock this article|already a subscriber\?)"""
    )

    private val RAW_LATEX_CMD_REGEX = Regex("""\\[a-zA-Z]+\s*(\{[^}]*\})?""")

    fun extract(html: String, sourceUrl: String, documentId: String): ExtractedWebArticle {
        val doc = Jsoup.parse(html, sourceUrl)
        val isArxivDoc = WebUrlSafety.resolveArxivInfo(sourceUrl) != null &&
            (doc.selectFirst(".ltx_document, article.ltx_document, .ltx_page_content") != null)
        return if (isArxivDoc) {
            extractArxivPaper(doc, sourceUrl, documentId)
        } else {
            extractGeneralArticle(doc, sourceUrl, documentId)
        }
    }

    private fun extractArxivPaper(doc: Document, sourceUrl: String, documentId: String): ExtractedWebArticle {
        val canonical = extractCanonicalUrl(doc) ?: sourceUrl
        val rawTitle = doc.selectFirst("h1.ltx_title_document, h1.ltx_title")?.let { cleanElementInlineText(it) }
            ?.takeIf { it.isNotBlank() }
            ?: extractTitle(doc)
        val authors = doc.select(".ltx_authors .ltx_personname")
            .map { cleanElementInlineText(it).trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
            .ifBlank { extractAuthor(doc) }
        val pubDate = doc.selectFirst(".ltx_dates")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: extractPublicationDate(doc)

        val root = doc.selectFirst("article.ltx_document, .ltx_document, .ltx_page_content") ?: doc.body()
        val coverCandidates = CoverExtractor.selectCoverCandidates(doc, sourceUrl, root)

        val blocks = mutableListOf<DocumentBlock>()
        var order = 0
        fun emit(type: BlockType, text: String, level: Int = 0, includeInSpeech: Boolean = true) {
            val cleaned = text.replace(Regex("""\s+"""), " ").trim()
            if (cleaned.isEmpty()) return
            blocks.add(
                DocumentBlock(
                    id = "${documentId}_web_$order",
                    documentId = documentId,
                    orderIndex = order++,
                    type = type,
                    headingLevel = level,
                    displayText = cleaned,
                    speakableText = cleaned,
                    anchor = SourceAnchor(pageIndex = 0),
                    includeInSpeech = includeInSpeech
                )
            )
        }

        // Paper title & author attribution (once!)
        emit(BlockType.HEADING, rawTitle, level = 1)
        if (!authors.isNullOrBlank()) {
            emit(BlockType.PARAGRAPH, "Authors: $authors")
        }

        // Abstract
        val abstractEl = root.selectFirst(".ltx_abstract")
        if (abstractEl != null) {
            emit(BlockType.HEADING, "Abstract", level = 2)
            abstractEl.select(".ltx_p").forEach { p ->
                emit(BlockType.PARAGRAPH, extractLatexNodeText(p))
            }
        }

        // Walk section hierarchy in document order (genuine chapters)
        var bodySectionCount = 0
        val topSections = root.select("section.ltx_section, section.ltx_appendix, section.ltx_bibliography")
        val contentTargets = if (topSections.isNotEmpty()) topSections else root.children()

        for (sec in contentTargets) {
            if (sec.hasClass("ltx_bibliography")) {
                emit(BlockType.HEADING, "References", level = 2)
                sec.select("li.ltx_bibitem").forEachIndexed { i, bib ->
                    val refText = extractLatexNodeText(bib)
                    if (refText.isNotBlank()) {
                        emit(BlockType.FOOTNOTE, refText, includeInSpeech = false)
                    }
                }
                continue
            }
            if (sec.hasClass("ltx_section") || sec.hasClass("ltx_appendix")) {
                bodySectionCount++
                walkArxivContainer(sec, depth = 2, ::emit)
            }
        }

        val plainText = blocks.filter { it.includeInSpeech }.joinToString("\n\n") { it.displayText }
        val totalWords = plainText.split(Regex("""\s+""")).count { it.isNotBlank() }

        val quality = when {
            bodySectionCount == 0 && totalWords < 350 -> ExtractionQuality.ABSTRACT_ONLY
            totalWords < 60 -> ExtractionQuality.LOW_CONTENT
            else -> ExtractionQuality.GOOD
        }
        val qualityMessage = when (quality) {
            ExtractionQuality.ABSTRACT_ONLY -> "Only the abstract was found in the HTML page. You can import the full PDF instead."
            ExtractionQuality.LOW_CONTENT -> "Very little paper content could be extracted from this page."
            else -> null
        }

        return ExtractedWebArticle(
            title = rawTitle,
            author = authors,
            websiteName = "arXiv",
            publicationDate = pubDate,
            canonicalUrl = canonical,
            sourceUrl = sourceUrl,
            blocks = blocks,
            plainText = plainText,
            isAcademicPaper = true,
            quality = quality,
            qualityMessage = qualityMessage,
            coverCandidates = coverCandidates
        )
    }

    private fun walkArxivContainer(
        el: Element,
        depth: Int,
        emit: (BlockType, String, Int, Boolean) -> Unit
    ) {
        for (child in el.children()) {
            val tag = child.tagName().lowercase()
            when {
                tag in setOf("h1", "h2", "h3", "h4", "h5", "h6") && child.hasClass("ltx_title") -> {
                    val headingText = cleanElementInlineText(child)
                    emit(BlockType.HEADING, headingText, depth.coerceIn(1, 4), true)
                }
                child.hasClass("ltx_subsection") -> walkArxivContainer(child, (depth + 1).coerceAtMost(4), emit)
                child.hasClass("ltx_subsubsection") -> walkArxivContainer(child, (depth + 2).coerceAtMost(4), emit)
                child.hasClass("ltx_para") || child.hasClass("ltx_p") -> {
                    val txt = extractLatexNodeText(child)
                    if (txt.isNotBlank()) emit(BlockType.PARAGRAPH, txt, 0, true)
                }
                child.hasClass("ltx_figure") -> {
                    child.selectFirst("figcaption, .ltx_caption")?.let { cap ->
                        emit(BlockType.CAPTION, extractLatexNodeText(cap), 0, true)
                    }
                }
                child.hasClass("ltx_table") -> {
                    child.selectFirst("figcaption, .ltx_caption")?.let { cap ->
                        emit(BlockType.CAPTION, extractLatexNodeText(cap), 0, true)
                    }
                    val tableText = extractTableReadableText(child.selectFirst("table") ?: child)
                    if (tableText.isNotBlank()) emit(BlockType.TABLE, tableText, 0, true)
                }
                child.hasClass("ltx_equation") || child.hasClass("ltx_eqn_table") -> {
                    val eqText = extractSingleMathRepresentation(child)
                    emit(BlockType.EQUATION, eqText, 0, true)
                }
                tag == "ul" || tag == "ol" || child.hasClass("ltx_itemize") || child.hasClass("ltx_enumerate") -> {
                    child.select("> li").forEachIndexed { idx, li ->
                        val prefix = if (tag == "ol" || child.hasClass("ltx_enumerate")) "${idx + 1}. " else ""
                        emit(BlockType.LIST_ITEM, "$prefix${extractLatexNodeText(li)}", 0, true)
                    }
                }
                else -> {
                    if (child.children().isNotEmpty()) {
                        walkArxivContainer(child, depth, emit)
                    }
                }
            }
        }
    }

    /**
     * Deduplicates LaTeXML math nodes so MathML, <annotation>, and visual spans are NEVER read twice.
     */
    private fun extractLatexNodeText(root: Element): String {
        val sb = StringBuilder()
        fun walk(node: Node) {
            when (node) {
                is TextNode -> sb.append(node.text())
                is Element -> {
                    val tag = node.tagName().lowercase()
                    if (tag == "annotation" || tag == "annotation-xml" || tag == "svg" || tag == "style" || tag == "script") return
                    if (tag == "math" || node.hasClass("ltx_Math")) {
                        sb.append(' ').append(extractSingleMathRepresentation(node)).append(' ')
                        return
                    }
                    if (node.hasClass("ltx_tag")) {
                        // Keep equation/figure tag brief
                        val t = node.text().trim()
                        if (t.isNotEmpty()) sb.append(t).append(' ')
                        return
                    }
                    node.childNodes().forEach(::walk)
                }
            }
        }
        walk(root)
        return sb.toString().replace(Regex("""\s+"""), " ").trim()
    }

    private fun extractSingleMathRepresentation(el: Element): String {
        val mathEl = if (el.tagName().equals("math", true)) el else el.selectFirst("math")
        val alt = mathEl?.attr("alttext")?.trim()?.takeIf { it.isNotBlank() }
        if (alt != null) {
            // If short and readable without dense LaTeX commands, speak it directly
            val stripped = alt
                .replace("\\times", " × ")
                .replace("\\pm", " ± ")
                .replace("\\leq", " ≤ ")
                .replace("\\geq", " ≥ ")
                .replace("\\neq", " ≠ ")
                .replace("\\approx", " ≈ ")
                .replace("\\cdot", " · ")
                .replace("\\alpha", "alpha")
                .replace("\\beta", "beta")
                .replace("\\gamma", "gamma")
                .replace("\\theta", "theta")
                .replace("\\lambda", "lambda")
                .replace("\\sigma", "sigma")
                .replace("\\mu", "mu")
                .replace("{", "")
                .replace("}", "")
                .replace("$", "")
                .trim()
            if (!RAW_LATEX_CMD_REGEX.containsMatchIn(stripped) && stripped.length <= 60) {
                return stripped.replace(Regex("""\s+"""), " ")
            }
        }
        val plainMath = mathEl?.selectFirst("mrow")?.text()?.trim()
            ?.takeIf { it.isNotBlank() && it.length <= 48 && !RAW_LATEX_CMD_REGEX.containsMatchIn(it) }
        return plainMath ?: "equation"
    }

    private fun extractGeneralArticle(doc: Document, sourceUrl: String, documentId: String): ExtractedWebArticle {
        val canonical = extractCanonicalUrl(doc) ?: sourceUrl
        val title = extractTitle(doc)
        val author = extractAuthor(doc)
        val websiteName = extractSiteName(doc, sourceUrl)
        val pubDate = extractPublicationDate(doc)

        // Check raw body for JS placeholder / login wall BEFORE stripping
        val rawBodyText = doc.body()?.text().orEmpty()
        val rawHtmlLower = doc.html().lowercase()
        val looksLikeJsShell = rawBodyText.trim().length < 220 &&
            (JS_PLACEHOLDER_REGEX.containsMatchIn(rawBodyText) ||
                rawHtmlLower.contains("id=\"__next\"") ||
                rawHtmlLower.contains("id=\"root\"") ||
                rawHtmlLower.contains("id=\"app\""))

        val working = doc.clone()
        working.select(NOISE_SELECTORS).remove()
        // Remove clearly non-article containers by class/id
        val toRemove = working.body()?.allElements?.filter { el ->
            el != working.body() &&
                el.tagName().lowercase() !in setOf("article", "main", "body", "html") &&
                (NOISE_CLASS_ID_REGEX.containsMatchIn(el.className()) || NOISE_CLASS_ID_REGEX.containsMatchIn(el.id())) &&
                el.select("p").sumOf { it.text().length } < 500
        }.orEmpty()
        toRemove.forEach { it.remove() }

        val bestRoot = findBestArticleContainer(working) ?: working.body()
        val coverCandidates = CoverExtractor.selectCoverCandidates(doc, sourceUrl, bestRoot)

        val blocks = mutableListOf<DocumentBlock>()
        var order = 0
        val titleNorm = title.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
        val authorNorm = author?.lowercase()?.replace(Regex("""[^\p{L}\p{N}]+"""), " ")?.trim().orEmpty()

        fun emit(type: BlockType, text: String, level: Int = 0) {
            val cleaned = text.replace(Regex("""\s+"""), " ").trim()
            if (cleaned.isEmpty()) return
            // Deduplicate repeated article title / author inside body
            val norm = cleaned.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
            if (type == BlockType.HEADING && order > 0 && norm == titleNorm) return
            if (type == BlockType.PARAGRAPH && order in 1..3 && authorNorm.isNotEmpty() &&
                (norm == authorNorm || norm == "by $authorNorm")
            ) return
            blocks.add(
                DocumentBlock(
                    id = "${documentId}_web_$order",
                    documentId = documentId,
                    orderIndex = order++,
                    type = type,
                    headingLevel = level,
                    displayText = cleaned,
                    speakableText = cleaned,
                    anchor = SourceAnchor(pageIndex = 0),
                    includeInSpeech = true
                )
            )
        }

        // Emit header title & byline once
        if (title.isNotBlank()) emit(BlockType.HEADING, title, level = 1)
        val byline = listOfNotNull(author?.takeIf { it.isNotBlank() }, websiteName?.takeIf { it.isNotBlank() }, pubDate?.takeIf { it.isNotBlank() })
            .joinToString(" • ")
        if (byline.isNotBlank() && blocks.size == 1) {
            emit(BlockType.CAPTION, byline)
        }

        if (bestRoot != null) {
            walkGeneralDom(bestRoot, ::emit)
        }

        val bodyBlocks = blocks.drop(if (byline.isNotBlank()) 2 else 1)
        val bodyText = bodyBlocks.joinToString("\n\n") { it.displayText }
        val totalWords = bodyText.split(Regex("""\s+""")).count { it.isNotBlank() }

        // Link density check
        val totalChars = (bestRoot?.text()?.length ?: 0).coerceAtLeast(1)
        val linkChars = bestRoot?.select("a")?.sumOf { it.text().length } ?: 0
        val linkDensity = linkChars.toFloat() / totalChars.toFloat()

        val hasLoginWall = LOGIN_WALL_REGEX.containsMatchIn(rawBodyText) && totalWords < 220

        val quality = when {
            looksLikeJsShell && totalWords < 80 -> ExtractionQuality.JS_PLACEHOLDER
            hasLoginWall -> ExtractionQuality.PAYWALL_OR_LOGIN
            linkDensity > 0.55f && totalWords < 300 -> ExtractionQuality.LINK_HEAVY
            totalWords < 50 && rawBodyText.length > 600 -> ExtractionQuality.LOW_CONTENT
            totalWords < 25 -> ExtractionQuality.LOW_CONTENT
            else -> ExtractionQuality.GOOD
        }

        val qualityMsg = when (quality) {
            ExtractionQuality.JS_PLACEHOLDER -> "This page appears to require JavaScript to render its article content."
            ExtractionQuality.PAYWALL_OR_LOGIN -> "This page appears to be behind a sign-in screen or subscription preview."
            ExtractionQuality.LINK_HEAVY -> "The extracted text is mostly navigation links rather than an article."
            ExtractionQuality.LOW_CONTENT -> "Very little readable article text could be extracted from this page."
            ExtractionQuality.ABSTRACT_ONLY -> "Only an abstract was extracted."
            ExtractionQuality.GOOD -> null
        }

        return ExtractedWebArticle(
            title = title.ifBlank { websiteName ?: "Web Article" },
            author = author,
            websiteName = websiteName,
            publicationDate = pubDate,
            canonicalUrl = canonical,
            sourceUrl = sourceUrl,
            blocks = blocks,
            plainText = blocks.joinToString("\n\n") { it.displayText },
            isAcademicPaper = false,
            quality = quality,
            qualityMessage = qualityMsg,
            coverCandidates = coverCandidates
        )
    }

    private fun findBestArticleContainer(doc: Document): Element? {
        val candidates = doc.select("article, main, [role=main], .meteredContent, section, div")
        var best: Element? = null
        var bestScore = -1.0

        for (el in candidates) {
            val paragraphs = el.select("p")
            if (paragraphs.isEmpty()) continue
            val pTextLen = paragraphs.sumOf { it.text().trim().length }
            if (pTextLen < 120) continue

            val elTextLen = el.text().trim().length.coerceAtLeast(1)
            val linkLen = el.select("a").sumOf { it.text().length }
            val linkDensity = linkLen.toDouble() / elTextLen.toDouble()
            val commaCount = paragraphs.sumOf { p -> p.text().count { it == ',' || it == '.' } }

            var score = pTextLen * (1.0 - linkDensity.coerceIn(0.0, 0.9))
            score += commaCount * 12.0
            when (el.tagName().lowercase()) {
                "article" -> score *= 1.45
                "main" -> score *= 1.35
                "section" -> score *= 1.05
            }
            if (el.attr("role").equals("main", true)) score *= 1.35
            if (el.hasClass("meteredContent")) score *= 1.35
            // Prefer tighter container over huge wrapper if scores are similar
            score /= (1.0 + (el.select("div").size * 0.008))

            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }
        return best
    }

    private fun walkGeneralDom(el: Element, emit: (BlockType, String, Int) -> Unit) {
        for (child in el.children()) {
            val tag = child.tagName().lowercase()
            if (tag in setOf("script", "style", "noscript", "svg", "nav", "footer", "aside", "form", "button")) continue
            when (tag) {
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    val lvl = tag.removePrefix("h").toIntOrNull()?.coerceIn(1, 4) ?: 2
                    emit(BlockType.HEADING, cleanElementInlineText(child), lvl)
                }
                "p" -> emit(BlockType.PARAGRAPH, cleanElementInlineText(child), 0)
                "blockquote" -> emit(BlockType.PARAGRAPH, cleanElementInlineText(child), 0)
                "figcaption" -> emit(BlockType.CAPTION, cleanElementInlineText(child), 0)
                "pre" -> {
                    val codeText = child.text().trim()
                    if (codeText.isNotEmpty() && codeText.length <= 2000) {
                        emit(BlockType.EQUATION, codeText, 0)
                    }
                }
                "ul", "ol" -> {
                    var itemNum = 1
                    for (li in child.children()) {
                        if (li.tagName().equals("li", true)) {
                            val nestedLists = li.select("> ul, > ol")
                            val clone = li.clone()
                            clone.select("> ul, > ol").remove()
                            val text = cleanElementInlineText(clone)
                            if (text.isNotBlank()) {
                                val prefix = if (tag == "ol") "${itemNum++}. " else ""
                                emit(BlockType.LIST_ITEM, "$prefix$text", 0)
                            }
                            nestedLists.forEach { walkGeneralDom(it, emit) }
                        }
                    }
                }
                "table" -> {
                    val tableText = extractTableReadableText(child)
                    if (tableText.isNotBlank()) emit(BlockType.TABLE, tableText, 0)
                }
                else -> walkGeneralDom(child, emit)
            }
        }
    }

    private fun extractTableReadableText(table: Element): String {
        val rows = table.select("tr")
        if (rows.isEmpty()) return ""
        val lines = mutableListOf<String>()
        for (tr in rows.take(40)) {
            val cells = tr.select("th, td").map { cleanElementInlineText(it).trim() }.filter { it.isNotBlank() }
            if (cells.isNotEmpty()) lines.add(cells.joinToString(", "))
        }
        return lines.joinToString(". ")
    }

    private fun cleanElementInlineText(el: Element): String =
        el.text().replace(Regex("""\s+"""), " ").trim()

    private fun extractCanonicalUrl(doc: Document): String? =
        doc.selectFirst("link[rel=canonical]")?.attr("abs:href")?.takeIf { it.isNotBlank() }
            ?.let { WebUrlSafety.normalizeAndValidateUrl(it).getOrNull() }
            ?: doc.selectFirst("meta[property=og:url]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?.let { WebUrlSafety.normalizeAndValidateUrl(it).getOrNull() }

    private fun extractTitle(doc: Document): String {
        val og = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
        if (!og.isNullOrBlank()) return og
        val tw = doc.selectFirst("meta[name=twitter:title]")?.attr("content")?.trim()
        if (!tw.isNullOrBlank()) return tw
        val h1 = doc.selectFirst("article h1, main h1, h1")?.text()?.trim()
        if (!h1.isNullOrBlank()) return h1
        val rawTitle = doc.title().trim()
        return rawTitle.substringBefore(" | ").substringBefore(" — ").substringBefore(" - ").trim().ifBlank { rawTitle }
    }

    private fun extractAuthor(doc: Document): String? {
        doc.selectFirst("meta[name=author], meta[property=article:author]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("http", true) }?.let { return it }
        parseJsonLdObjects(doc).forEach { obj ->
            val auth = obj.opt("author")
            when (auth) {
                is JSONObject -> auth.optString("name").takeIf { it.isNotBlank() }?.let { return it }
                is JSONArray -> {
                    val names = (0 until auth.length()).mapNotNull { i ->
                        (auth.opt(i) as? JSONObject)?.optString("name")?.takeIf { it.isNotBlank() }
                            ?: auth.optString(i).takeIf { it.isNotBlank() }
                    }
                    if (names.isNotEmpty()) return names.joinToString(", ")
                }
                is String -> if (auth.isNotBlank()) return auth
            }
        }
        return doc.selectFirst("[rel=author], .byline, .author-name, [data-testid=authorName]")?.text()?.trim()
            ?.takeIf { it.isNotBlank() && it.length < 100 }
    }

    private fun extractSiteName(doc: Document, sourceUrl: String): String? =
        doc.selectFirst("meta[property=og:site_name]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: runCatching { URI(sourceUrl).host?.removePrefix("www.") }.getOrNull()

    private fun extractPublicationDate(doc: Document): String? {
        doc.selectFirst("meta[property=article:published_time], meta[name=publish-date], meta[name=date]")
            ?.attr("content")?.trim()?.takeIf { it.isNotBlank() }?.let { return it.take(10) }
        parseJsonLdObjects(doc).forEach { obj ->
            obj.optString("datePublished").takeIf { it.isNotBlank() }?.let { return it.take(10) }
        }
        return doc.selectFirst("time[datetime]")?.attr("datetime")?.trim()?.take(10)?.takeIf { it.isNotBlank() }
    }

    internal fun parseJsonLdObjects(doc: Document): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        for (script in doc.select("script[type=application/ld+json]")) {
            val raw = script.data().trim()
            if (raw.isEmpty()) continue
            runCatching {
                when {
                    raw.startsWith("{") -> {
                        val obj = JSONObject(raw)
                        out.add(obj)
                        val graph = obj.optJSONArray("@graph")
                        if (graph != null) {
                            for (i in 0 until graph.length()) {
                                graph.optJSONObject(i)?.let(out::add)
                            }
                        }
                    }
                    raw.startsWith("[") -> {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let(out::add)
                        }
                    }
                }
            }
        }
        return out
    }
}
