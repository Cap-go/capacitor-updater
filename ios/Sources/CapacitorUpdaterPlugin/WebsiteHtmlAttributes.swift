import CryptoKit
import Foundation

/// HTML attribute values (character references, `style` CSS) and Subresource Integrity for website-mode crawling,
/// kept apart from the crawler for readability.
extension WebsiteModeUpdater {
    private static let namedReferences: [(name: String, value: String)] = [
        ("&amp;", "&"), ("&lt;", "<"), ("&gt;", ">"), ("&quot;", "\""), ("&apos;", "'"),
        ("&AMP;", "&"), ("&LT;", "<"), ("&GT;", ">"), ("&QUOT;", "\"")
    ]

    /// Decodes the character references of an HTML attribute value, as the browser does before using it as a URL:
    /// `&amp; &lt; &gt; &quot; &apos;` (named, only with their `;`; also `&AMP; &LT; &GT; &QUOT;`) and numeric
    /// `&#NN;` / `&#xHH;` (`;` optional). A numeric reference to NUL, a surrogate or past U+10FFFF decodes to U+FFFD.
    /// Anything else, including other named references, is kept as written.
    static func decodeHtmlAttribute(_ value: String) -> String {
        guard value.contains("&") else {
            return value
        }
        let scalars = Array(value.unicodeScalars)
        let count = scalars.count
        var out = String.UnicodeScalarView()
        var index = 0
        while index < count {
            let scalar = scalars[index]
            guard scalar == "&" else {
                out.append(scalar)
                index += 1
                continue
            }
            if index + 1 < count, scalars[index + 1] == "#" {
                var cursor = index + 2
                let hex = cursor < count && (scalars[cursor] == "x" || scalars[cursor] == "X")
                if hex {
                    cursor += 1
                }
                let digitsStart = cursor
                var codePoint: UInt64 = 0
                while cursor < count, let digit = asciiDigit(scalars[cursor], hex: hex) {
                    codePoint = min(codePoint * (hex ? 16 : 10) + UInt64(digit), 0x110000)
                    cursor += 1
                }
                if cursor == digitsStart {
                    out.append(scalar)
                    index += 1
                    continue
                }
                if cursor < count, scalars[cursor] == ";" {
                    cursor += 1
                }
                let decoded = codePoint == 0 ? nil : Unicode.Scalar(UInt32(codePoint))
                out.append(decoded ?? "\u{FFFD}")
                index = cursor
                continue
            }
            if let reference = namedReferences.first(where: { hasScalarPrefix(scalars, at: index, $0.name) }) {
                out.append(contentsOf: reference.value.unicodeScalars)
                index += reference.name.unicodeScalars.count
            } else {
                out.append(scalar)
                index += 1
            }
        }
        return String(out)
    }

    private static func asciiDigit(_ scalar: Unicode.Scalar, hex: Bool) -> Int? {
        switch scalar.value {
        case 48...57:
            return Int(scalar.value - 48)
        case 65...70 where hex:
            return Int(scalar.value - 55)
        case 97...102 where hex:
            return Int(scalar.value - 87)
        default:
            return nil
        }
    }

    private static func hasScalarPrefix(_ scalars: [Unicode.Scalar], at index: Int, _ prefix: String) -> Bool {
        let needle = Array(prefix.unicodeScalars)
        return index + needle.count <= scalars.count && Array(scalars[index..<(index + needle.count)]) == needle
    }

    /// Escapes a value written into an HTML attribute (quoted with either quote, or unquoted): `& " ' < >`.
    static func escapeHtmlAttribute(_ value: String) -> String {
        var out = ""
        out.reserveCapacity(value.count)
        for scalar in value.unicodeScalars {
            switch scalar {
            case "&": out += "&amp;"
            case "\"": out += "&quot;"
            case "'": out += "&#39;"
            case "<": out += "&lt;"
            case ">": out += "&gt;"
            default: out.unicodeScalars.append(scalar)
            }
        }
        return out
    }

    /// Same as `escapeHtmlAttribute(_:)`; for an unquoted value also escapes what would end or break it (HTML
    /// whitespace, `=` and backtick), so `background:&#32;url(/a.png)` keeps its declaration once decoded and rewritten.
    static func escapeHtmlAttribute(_ value: String, unquoted: Bool) -> String {
        let escaped = escapeHtmlAttribute(value)
        guard unquoted else {
            return escaped
        }
        var out = ""
        out.reserveCapacity(escaped.count)
        for scalar in escaped.unicodeScalars {
            switch scalar {
            case " ": out += "&#32;"
            case "\t": out += "&#9;"
            case "\n": out += "&#10;"
            case "\u{0C}": out += "&#12;"
            case "\r": out += "&#13;"
            case "=": out += "&#61;"
            case "`": out += "&#96;"
            default: out.unicodeScalars.append(scalar)
            }
        }
        return out
    }

    private static let unquotedAttributeValue = #"[^\s"'>][^\s>]*"#
    /// One attribute of a start tag: name (1) and value, double quoted (2), single quoted (3) or unquoted (4).
    private static let tagAttributePattern = #"\s+([\w:.@-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|("#
        + unquotedAttributeValue + #")))?"#
    private static let tagAttributeRegex = try? NSRegularExpression(pattern: tagAttributePattern)
    /// Hash algorithms of integrity metadata, weakest first (the browser only checks the strongest one present).
    private static let sriAlgorithms = ["sha256", "sha384", "sha512"]

    /// Subresource Integrity of an HTML document: the `integrity` of each `<script src>` / `<link href>` whose installed
    /// file differs from the fetched one (`installedIntegrity` non-nil, e.g. URLs rewritten inside it) is replaced by a
    /// digest of the installed bytes, with the strongest algorithm of the original metadata. Integrity of unchanged
    /// files, and metadata without a supported algorithm (which the browser does not check), is kept. Only real start
    /// tags are read (`htmlStartTagRanges`): tag-like text in comments or raw text (`<textarea>`, `<script>` code) is
    /// left untouched.
    /// - Parameter installedIntegrity: `<alg>-<base64 digest>` of the installed file a URL maps to, for an algorithm,
    ///   when its bytes differ from the fetched ones; otherwise nil
    static func updateSubresourceIntegrity(
        _ html: String,
        baseUrl: URL,
        rootUrl: URL,
        installedIntegrity: (URL, String) throws -> String?
    ) rethrows -> String {
        guard html.lowercased().contains("integrity") else {
            return html
        }
        let source = html as NSString
        let mutable = NSMutableString(string: html)
        // Replace from the end so earlier ranges stay valid.
        for tag in htmlStartTagRanges(html).reversed() {
            let name = tagName(source, tagStart: tag.location)
            guard name == "script" || name == "link" else {
                continue
            }
            let attributes = attributeValueRanges(source, tag: tag)
            guard let url = attributes[name == "script" ? "src" : "href"], let integrity = attributes["integrity"],
                  let algorithm = strongestIntegrityAlgorithm(source.substring(with: integrity)),
                  let resolved = sameOriginUrl(decodeHtmlAttribute(source.substring(with: url)), baseUrl: baseUrl, rootUrl: rootUrl),
                  let updated = try installedIntegrity(resolved, algorithm) else {
                continue
            }
            mutable.replaceCharacters(in: integrity, with: updated)
        }
        return mutable as String
    }

    /// Lowercased name of the start tag at `tagStart` (up to whitespace, `/` or `>`).
    private static func tagName(_ html: NSString, tagStart: Int) -> String {
        let terminators: Set<UInt16> = [32, 9, 10, 12, 13, UInt16(UInt8(ascii: "/")), UInt16(UInt8(ascii: ">"))]
        var end = tagStart + 1
        while end < html.length, !terminators.contains(html.character(at: end)) {
            end += 1
        }
        return html.substring(with: NSRange(location: tagStart + 1, length: end - tagStart - 1)).lowercased()
    }

    /// Value ranges of the attributes of a start tag, by lowercased name. Like the HTML parser, only the first of
    /// duplicated attributes counts; attributes without a value are left out.
    private static func attributeValueRanges(_ html: NSString, tag: NSRange) -> [String: NSRange] {
        guard let regex = tagAttributeRegex else {
            return [:]
        }
        var result: [String: NSRange] = [:]
        var seen = Set<String>()
        let region = NSRange(location: tag.location + 1, length: tag.length - 1)
        for attribute in regex.matches(in: html as String, options: [], range: region) {
            let name = html.substring(with: attribute.range(at: 1)).lowercased()
            guard seen.insert(name).inserted else {
                continue
            }
            if let value = (2...4).map({ attribute.range(at: $0) }).first(where: { $0.location != NSNotFound }) {
                result[name] = value
            }
        }
        return result
    }

    /// Value ranges of the `style` attribute of each real start tag, in document order.
    static func styleAttributeRanges(_ html: String) -> [NSRange] {
        guard html.lowercased().contains("style") else {
            return []
        }
        let source = html as NSString
        return htmlStartTagRanges(html).compactMap { attributeValueRanges(source, tag: $0)["style"] }
    }

    /// True when `position` is inside one of the sorted, disjoint `ranges`.
    static func isInside(_ ranges: [NSRange], _ position: Int) -> Bool {
        var low = 0
        var high = ranges.count - 1
        while low <= high {
            let mid = (low + high) / 2
            if position < ranges[mid].location {
                high = mid - 1
            } else if position >= ranges[mid].location + ranges[mid].length {
                low = mid + 1
            } else {
                return true
            }
        }
        return false
    }

    /// CSS `url()` / `@import` of an HTML document: outside start tags (`<style>` bodies) the CSS is literal; in a
    /// `style` attribute it is an attribute value, so it is rewritten decoded and escaped back.
    static func rewriteHtmlCss(_ html: String, pattern: String, rewrite: (String) -> String?) -> String {
        let literal = rewriteMatches(html, pattern: pattern, skip: htmlStartTagRanges(html), rewrite: rewrite)
        let source = literal as NSString
        let mutable = NSMutableString(string: literal)
        for style in styleAttributeRanges(literal).reversed() {
            let decoded = decodeHtmlAttribute(source.substring(with: style))
            let rewritten = rewriteMatches(decoded, pattern: pattern, rewrite: rewrite)
            if rewritten != decoded {
                // An unquoted value ends at whitespace: keep its quoting and escape what would end or break it.
                let before = style.location > 0 ? source.character(at: style.location - 1) : 0
                let unquoted = before != UInt16(UInt8(ascii: "\"")) && before != UInt16(UInt8(ascii: "'"))
                mutable.replaceCharacters(in: style, with: escapeHtmlAttribute(rewritten, unquoted: unquoted))
            }
        }
        return mutable as String
    }

    /// Same-origin URLs a parsed file (CSS, JS or HTML page) references when served from `contentUrl`, discovered the
    /// same way as during the crawl. Two directories serving the same bytes are equivalent when these are equal.
    static func dependencies(_ assetUrl: URL, response: FetchResponse, contentUrl: URL, rootUrl: URL) throws -> Set<String> {
        var result = Set<String>()
        let collect = { (asset: Asset) in _ = result.insert(asset.url.absoluteString) }
        let text = text(response.data)
        if isCss(assetUrl, contentType: response.contentType) {
            try discoverMarkupAssets(text, baseUrl: contentUrl, rootUrl: rootUrl, fromEntryHtml: false, onAsset: collect)
        } else if isJavaScript(assetUrl, contentType: response.contentType) {
            discoverJavaScriptAssets(text, baseUrl: contentUrl, rootUrl: rootUrl, onAsset: collect)
        } else {
            let pageBase = effectiveBaseUrl(text, documentUrl: contentUrl, rootUrl: rootUrl)
            result.insert("base:" + pageBase.absoluteString)
            try discoverMarkupAssets(
                stripHtmlComments(text), baseUrl: pageBase, rootUrl: rootUrl, fromEntryHtml: false, html: true, onAsset: collect
            )
        }
        return result
    }

    /// Strongest supported algorithm (sha256, sha384, sha512) of integrity `metadata`, or nil.
    static func strongestIntegrityAlgorithm(_ metadata: String) -> String? {
        var strongest = -1
        for token in decodeHtmlAttribute(metadata).split(whereSeparator: { $0.isWhitespace }) {
            guard let dash = token.firstIndex(of: "-"), dash != token.startIndex,
                  let index = sriAlgorithms.firstIndex(of: token[..<dash].lowercased()) else {
                continue
            }
            strongest = max(strongest, index)
        }
        return strongest < 0 ? nil : sriAlgorithms[strongest]
    }

    /// Digest of a file with `algorithm` (sha256, sha384, sha512), hashed while streamed (the body is not kept).
    static func fileDigest(_ file: URL, algorithm: String) throws -> Data {
        switch algorithm {
        case "sha384":
            return try streamDigest(file, hasher: SHA384())
        case "sha512":
            return try streamDigest(file, hasher: SHA512())
        default:
            return try streamDigest(file, hasher: SHA256())
        }
    }

    private static func streamDigest<Hasher: HashFunction>(_ file: URL, hasher: Hasher) throws -> Data {
        var hasher = hasher
        let handle = try FileHandle(forReadingFrom: file)
        defer {
            try? handle.close()
        }
        while let chunk = try handle.read(upToCount: 64 * 1024), !chunk.isEmpty {
            hasher.update(data: chunk)
        }
        return Data(hasher.finalize())
    }
}
