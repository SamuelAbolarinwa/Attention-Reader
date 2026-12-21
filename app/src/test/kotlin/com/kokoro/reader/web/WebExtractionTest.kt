package com.kokoro.reader.web

import com.kokoro.reader.data.model.BlockType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebExtractionTest {

    @Test
    fun urlSafetyBlocksUnsafeSchemesCredentialsAndPrivateHosts() {
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("javascript:alert(1)").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("file:///etc/passwd").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("https://user:pass@example.com/a").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("http://127.0.0.1:8080/secret").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("http://192.168.1.5/admin").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("http://10.0.0.1/").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("http://localhost/foo").isFailure)

        val cleaned = WebUrlSafety.normalizeAndValidateUrl("https://example.com/post?utm_source=x&fbclid=abc&page=2").getOrThrow()
        assertEquals("https://example.com/post?page=2", cleaned)
    }

    @Test
    fun resolvesArxivUrlsPreservingExplicitVersions() {
        val abs = WebUrlSafety.resolveArxivInfo("https://arxiv.org/abs/2610.27045v1")
        assertNotNull(abs)
        assertEquals("2610.27045v1", abs!!.paperId)
        assertEquals("https://arxiv.org/html/2610.27045v1", abs.htmlUrl)
        assertEquals("https://arxiv.org/pdf/2610.27045v1.pdf", abs.pdfUrl)

        val html = WebUrlSafety.resolveArxivInfo("https://arxiv.org/html/2408.09869v2")
        assertEquals("2408.09869v2", html!!.paperId)
        assertNull(WebUrlSafety.resolveArxivInfo("https://example.com/abs/2408.09869"))
    }

    @Test
    fun detectsAmbiguousSharedTextWithUrlAndSubstantialProse() {
        val pure = WebUrlSafety.extractUrlFromSharedText("https://arxiv.org/abs/2408.09869")
        assertEquals("https://arxiv.org/abs/2408.09869", pure.extractedUrl)
        assertFalse(pure.isAmbiguous)

        val chromeShare = WebUrlSafety.extractUrlFromSharedText("Docling Technical Report https://arxiv.org/abs/2408.09869")
        assertEquals("https://arxiv.org/abs/2408.09869", chromeShare.extractedUrl)
        assertFalse(chromeShare.isAmbiguous)

        val longProse = "Here is a substantial passage describing robotics research and why perception-action loops matter in unstructured environments. " +
            "We evaluated multiple baselines across indoor navigation benchmarks with consistent improvements. https://example.com/paper"
        val ambiguous = WebUrlSafety.extractUrlFromSharedText(longProse)
        assertTrue(ambiguous.isAmbiguous)
        assertEquals("https://example.com/paper", ambiguous.extractedUrl)
    }

    @Test
    fun extractsConventionalArticleWithOgImageAndStripsChrome() {
        val html = """
            <html>
            <head>
              <title>Field Robotics — Example News</title>
              <meta property="og:title" content="Field Robotics Breakthrough">
              <meta property="og:site_name" content="Example News">
              <meta property="og:image:secure_url" content="/images/hero-robot.jpg">
              <meta name="author" content="Ada Lovelace">
            </head>
            <body>
              <nav><a href="/">Home</a><a href="/news">News</a></nav>
              <div class="cookie-banner">Accept cookies to continue</div>
              <article>
                <h1>Field Robotics Breakthrough</h1>
                <p>By Ada Lovelace</p>
                <p>Autonomous robots operated reliably across rough terrain during extended trials, adapting rapidly to unexpected obstacles and sensor noise.</p>
                <h2>Key Findings</h2>
                <ul><li>Improved stability</li><li>Lower power draw</li></ul>
                <ol><li>First phase</li><li>Second phase</li></ol>
              </article>
              <div class="related-posts"><a href="/other">Other article</a></div>
              <footer>Copyright 2026</footer>
            </body>
            </html>
        """.trimIndent()

        val art = WebArticleExtractor.extract(html, "https://example.com/robotics", "doc1")
        assertEquals(ExtractionQuality.GOOD, art.quality)
        assertEquals("Field Robotics Breakthrough", art.title)
        assertEquals("Ada Lovelace", art.author)
        assertEquals("Example News", art.websiteName)
        assertFalse(art.plainText.contains("Accept cookies"))
        assertFalse(art.plainText.contains("Copyright 2026"))
        assertTrue(art.plainText.contains("1. First phase"))
        // Deduplicated title: appears only once as heading
        assertEquals(1, art.blocks.count { it.type == BlockType.HEADING && it.displayText == "Field Robotics Breakthrough" })
        // Relative OG image resolved properly
        assertEquals("https://example.com/images/hero-robot.jpg", art.coverCandidates.firstOrNull())
    }

    @Test
    fun filtersGenericLogosAndHandlesNoArtwork() {
        val html = """
            <html>
            <head>
              <meta property="og:image" content="https://example.com/assets/site-logo.png">
            </head>
            <body>
              <article>
                <h1>Minimal Essay</h1>
                <img src="https://example.com/author-avatar.jpg" width="400" height="400">
                <p>This essay contains no suitable cover artwork, only a long-form discussion about attention, memory, and calm offline reading experiences on mobile devices.</p>
                <p>By filtering logos and avatars, the library preserves its clean generated fallback cover instead of showing misleading branding graphics.</p>
              </article>
            </body>
            </html>
        """.trimIndent()

        val art = WebArticleExtractor.extract(html, "https://example.com/essay", "doc2")
        assertEquals(ExtractionQuality.GOOD, art.quality)
        assertTrue(art.coverCandidates.isEmpty())
    }

    @Test
    fun extractsArxivLatexHtmlAndDeduplicatesMathML() {
        val html = """
            <html>
            <head><title>Sample Paper</title></head>
            <body>
              <article class="ltx_document">
                <h1 class="ltx_title ltx_title_document">Attention for Robotics</h1>
                <div class="ltx_authors"><span class="ltx_personname">Jane Doe</span></div>
                <div class="ltx_abstract">
                  <p class="ltx_p">We introduce a fast policy achieving 95% accuracy with O(n²) complexity.</p>
                </div>
                <section class="ltx_section">
                  <h2 class="ltx_title">1 Introduction</h2>
                  <div class="ltx_para">
                    <p class="ltx_p">Our model computes <math alttext="x + y"><mrow><mi>x</mi><mo>+</mo><mi>y</mi></mrow><annotation encoding="application/x-tex">\frac{x+y}{z}</annotation></math> in real time across indoor benchmarks with low latency and robust tracking.</p>
                  </div>
                  <figure class="ltx_figure">
                    <figcaption class="ltx_caption">Figure 1: System pipeline.</figcaption>
                  </figure>
                </section>
                <section class="ltx_section">
                  <h2 class="ltx_title">2 Methods</h2>
                  <div class="ltx_para">
                    <p class="ltx_p">We combine perception and planning modules using ROS 2, LoRA adapters, and VLA-7B backbones for rapid adaptation.</p>
                  </div>
                </section>
                <section class="ltx_bibliography">
                  <li class="ltx_bibitem">Ref 1. Smith et al.</li>
                </section>
              </article>
            </body>
            </html>
        """.trimIndent()

        val art = WebArticleExtractor.extract(html, "https://arxiv.org/html/2610.27045v1", "ax1")
        assertTrue(art.isAcademicPaper)
        assertEquals(ExtractionQuality.GOOD, art.quality)
        assertEquals("Attention for Robotics", art.title)
        assertEquals("Jane Doe", art.author)
        // MathML read ONCE (not duplicated with annotation raw LaTeX)
        assertTrue(art.plainText.contains("x + y"))
        assertFalse(art.plainText.contains("\\frac"))
        assertTrue(art.blocks.any { it.type == BlockType.HEADING && it.displayText == "1 Introduction" })
        assertTrue(art.blocks.any { it.type == BlockType.CAPTION && it.displayText.contains("Figure 1") })
        assertTrue(art.blocks.any { it.type == BlockType.FOOTNOTE && !it.includeInSpeech })
    }

    @Test
    fun detectsAbstractOnlyArxivJsShellAndLoginWall() {
        val abstractOnly = """
            <html><body><article class="ltx_document">
              <h1 class="ltx_title">Short Paper</h1>
              <div class="ltx_abstract"><p class="ltx_p">Just an abstract without sections.</p></div>
            </article></body></html>
        """.trimIndent()
        assertEquals(
            ExtractionQuality.ABSTRACT_ONLY,
            WebArticleExtractor.extract(abstractOnly, "https://arxiv.org/html/2501.00001v1", "ax2").quality
        )

        val jsShell = """<html><body><div id="root"></div><p>Please enable JavaScript to continue.</p></body></html>"""
        assertEquals(
            ExtractionQuality.JS_PLACEHOLDER,
            WebArticleExtractor.extract(jsShell, "https://spa.example.com/post", "js1").quality
        )

        val loginWall = """<html><body><article><h1>Premium Story</h1><p>Sign in to continue reading this members-only story.</p></article></body></html>"""
        assertEquals(
            ExtractionQuality.PAYWALL_OR_LOGIN,
            WebArticleExtractor.extract(loginWall, "https://news.example.com/paywall", "pw1").quality
        )
    }
}
