// NEW: server mode (docs/specs/server-mode.md, F14). The XML document an S3-compatible bucket answers an error with:
// `<Error><Code>NoSuchKey</Code>...</Error>`. Only a whole document with `Error` at its root says what the bucket
// meant, so a proxy's page that merely contains those words is not read as the bucket's answer.
package splice.server.backup

import org.w3c.dom.Element
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import splice.core.util.HandledFailures
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory

internal class S3ErrorDocument(private val body: ByteArray) {
    /** The text of the `Code` directly under the `Error` root; null when [body] is not one whole S3 error document. */
    fun code(): String? {
        val root = root()?.takeIf { it.tagName == S3_ERROR_TAG } ?: return null
        val children = root.childNodes
        val codes = (0 until children.length).map(children::item).filter { it is Element && it.tagName == S3_CODE_TAG }
        return codes.singleOrNull()?.textContent?.trim()?.takeIf(String::isNotEmpty)
    }

    private fun root(): Element? {
        if (body.isEmpty() || body.size > MAX_S3_ERROR_BYTES) return null
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature(NO_DOCTYPE_FEATURE, true)
        val builder = factory.newDocumentBuilder()
        // The parser's own handler prints each fault to stderr; this one only throws it.
        builder.setErrorHandler(DefaultHandler())
        return try {
            builder.parse(ByteArrayInputStream(body)).documentElement
        } catch (failure: SAXException) {
            HandledFailures.record("s3_error_document.not_xml", failure)
            null
        } catch (failure: IOException) {
            HandledFailures.record("s3_error_document.not_text", failure)
            null
        }
    }
}

// why: S3 XML error bodies (NoSuchKey, NoSuchBucket) are a few hundred bytes; 4 KiB bounds parsing unexpected 404s.
private const val MAX_S3_ERROR_BYTES = 4096

private const val S3_ERROR_TAG = "Error"
private const val S3_CODE_TAG = "Code"

// why: an error document needs no DTD, and refusing one keeps the parser from fetching or expanding entities.
private const val NO_DOCTYPE_FEATURE = "http://apache.org/xml/features/disallow-doctype-decl"
