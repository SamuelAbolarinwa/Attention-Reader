package com.kokoro.reader.web

import java.io.File

sealed class WebImportResult {
    data class Success(val article: ExtractedWebArticle) : WebImportResult()
    data class LowQuality(val article: ExtractedWebArticle, val reason: String) : WebImportResult()
    data class PdfResponse(val finalUrl: String, val tempPdf: File, val suggestedName: String) : WebImportResult()
    data class OfferArxivPdf(val paperId: String, val pdfUrl: String, val reason: String) : WebImportResult()
    data class Failure(val message: String, val fallbackUrl: String? = null) : WebImportResult()
}

/**
 * Coordinates safe fetching, arXiv HTML-first resolution (with PDF fallback),
 * general article extraction, and quality assessment.
 */
object WebImporter {

    fun fetchAndExtract(
        rawUrl: String,
        documentId: String,
        tempPdfDir: File,
        isCancelled: () -> Boolean = { false }
    ): WebImportResult {
        val validUrl = WebUrlSafety.normalizeAndValidateUrl(rawUrl).getOrElse {
            return WebImportResult.Failure(it.message ?: "Invalid URL.")
        }

        // Dedicated arXiv flow: resolve /abs/ or /html/ -> try full HTML first, offer PDF if unavailable
        val arxiv = WebUrlSafety.resolveArxivInfo(validUrl)
        if (arxiv != null) {
            if (validUrl.contains("/pdf/", ignoreCase = true)) {
                return WebImportResult.OfferArxivPdf(
                    paperId = arxiv.paperId,
                    pdfUrl = arxiv.pdfUrl,
                    reason = "This link points to an arXiv PDF. Import the PDF or try the HTML version first?"
                )
            }
            when (val res = WebFetcher.fetchPage(arxiv.htmlUrl, tempPdfDir, isCancelled)) {
                is FetchResult.Html -> {
                    val article = WebArticleExtractor.extract(res.html, res.finalUrl, documentId)
                    return if (article.quality == ExtractionQuality.GOOD) {
                        WebImportResult.Success(article)
                    } else {
                        WebImportResult.OfferArxivPdf(
                            paperId = arxiv.paperId,
                            pdfUrl = arxiv.pdfUrl,
                            reason = article.qualityMessage
                                ?: "Full HTML paper is not available for arXiv:${arxiv.paperId}. Import the PDF instead?"
                        )
                    }
                }
                is FetchResult.Pdf -> {
                    return WebImportResult.PdfResponse(res.finalUrl, res.tempFile, "${arxiv.paperId}.pdf")
                }
                is FetchResult.Failure -> {
                    return WebImportResult.OfferArxivPdf(
                        paperId = arxiv.paperId,
                        pdfUrl = arxiv.pdfUrl,
                        reason = "HTML version unavailable for arXiv:${arxiv.paperId} (${res.message}). Import the PDF instead?"
                    )
                }
            }
        }

        // Standard public webpage flow
        return when (val res = WebFetcher.fetchPage(validUrl, tempPdfDir, isCancelled)) {
            is FetchResult.Pdf -> WebImportResult.PdfResponse(res.finalUrl, res.tempFile, res.suggestedName)
            is FetchResult.Failure -> WebImportResult.Failure(res.message, fallbackUrl = validUrl)
            is FetchResult.Html -> {
                val article = WebArticleExtractor.extract(res.html, res.finalUrl, documentId)
                if (article.quality == ExtractionQuality.GOOD) {
                    WebImportResult.Success(article)
                } else {
                    WebImportResult.LowQuality(
                        article = article,
                        reason = article.qualityMessage ?: "This page produced limited readable content."
                    )
                }
            }
        }
    }
}
