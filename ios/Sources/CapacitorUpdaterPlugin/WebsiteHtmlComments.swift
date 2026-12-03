import CryptoKit
import Foundation

/// HTML comment removal for website-mode markup discovery, kept apart from the crawler for readability.
extension WebsiteModeUpdater {
    /// HTML with each `<!-- ... -->` (ended by the first `-->` or `--!>`; an unterminated one runs to the end;
    /// `<!-->` and `<!--->` are empty comments)
    /// replaced by a space, so a commented-out
    /// `<script src>` never becomes a required asset that 404s. HTML discovery only: CSS/JS and the rewrite keep it.
    /// The text of raw text elements the browser never parses as markup (`<textarea>`, `<title>`, `<noscript>`, ...)
    /// is replaced by a space too, so `<textarea><script src="/old.js"></textarea>` is not discovered; `<style>`
    /// (CSS `url()`) and `<script>` (markup the code may write) keep their text, and start tags keep their attributes.
    static func stripHtmlComments(_ html: String) -> String {
        // Markup delimiters are ASCII, so scanning UTF-16 units never splits a surrogate pair.
        let units = Array(html.utf16)
        let count = units.count
        var out: [UInt16] = []
        out.reserveCapacity(count)
        var index = 0
        while index < count {
            let unit = units[index]
            guard unit == lessThan, index + 1 < count else {
                out.append(unit)
                index += 1
                continue
            }
            if hasPrefix(units, at: index, "<!--") {
                out.append(space)
                // "<!-->" and "<!--->" are complete (empty) comments for the HTML parser (abrupt closing).
                if hasPrefix(units, at: index, "<!-->") {
                    index += 5
                    continue
                }
                if hasPrefix(units, at: index, "<!--->") {
                    index += 6
                    continue
                }
                // A comment ends at the first "-->" or "--!>" (both close it for the HTML parser).
                guard let end = commentEnd(units, from: index + 4) else {
                    break
                }
                index = end
                continue
            }
            let next = units[index + 1]
            guard isAsciiLetter(next) || next == slash || next == bang || next == question else {
                out.append(unit)
                index += 1
                continue
            }
            // A tag is copied whole: "<!--" inside a quoted attribute value is attribute text, not a comment.
            let tagEnd = htmlTagEnd(units, from: index + 1)
            out.append(contentsOf: units[index..<tagEnd])
            let rawText = rawTextElementName(units, tagStart: index, tagEnd: tagEnd)
            index = tagEnd
            if let rawText {
                // Raw text elements (script, style, ...) hold no markup until their end tag, so no comments either.
                let close = indexOfEndTag(units, name: rawText, from: index)
                if rawText == "script" || rawText == "style" {
                    out.append(contentsOf: units[index..<close])
                } else {
                    out.append(space)
                }
                index = close
            }
        }
        return String(decoding: out, as: UTF16.self)
    }

    private static let lessThan = UInt16(UInt8(ascii: "<"))
    private static let greaterThan = UInt16(UInt8(ascii: ">"))
    private static let space = UInt16(UInt8(ascii: " "))
    private static let slash = UInt16(UInt8(ascii: "/"))
    private static let bang = UInt16(UInt8(ascii: "!"))
    private static let question = UInt16(UInt8(ascii: "?"))
    private static let equals = UInt16(UInt8(ascii: "="))
    private static let doubleQuote = UInt16(UInt8(ascii: "\""))
    private static let singleQuote = UInt16(UInt8(ascii: "'"))
    private static let rawTextElements = ["script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes", "noscript"]

    private static func isAsciiLetter(_ unit: UInt16) -> Bool {
        (unit >= 65 && unit <= 90) || (unit >= 97 && unit <= 122)
    }

    private static func isHtmlWhitespace(_ unit: UInt16) -> Bool {
        unit == 32 || unit == 9 || unit == 10 || unit == 12 || unit == 13
    }

    private static func lowercased(_ unit: UInt16) -> UInt16 {
        (unit >= 65 && unit <= 90) ? unit + 32 : unit
    }

    private static func hasPrefix(_ units: [UInt16], at index: Int, _ prefix: String, caseInsensitive: Bool = false) -> Bool {
        let needle = Array(prefix.utf16)
        guard index + needle.count <= units.count else {
            return false
        }
        for offset in 0..<needle.count {
            let unit = caseInsensitive ? lowercased(units[index + offset]) : units[index + offset]
            if unit != needle[offset] {
                return false
            }
        }
        return true
    }

    private static func find(_ units: [UInt16], _ needle: String, from: Int) -> Int? {
        var index = from
        while index < units.count {
            if hasPrefix(units, at: index, needle) {
                return index
            }
            index += 1
        }
        return nil
    }

    /// Index just past the first `-->` or `--!>` at or after `from`, or nil when the comment is unterminated.
    private static func commentEnd(_ units: [UInt16], from: Int) -> Int? {
        var index = from
        while let dashes = find(units, "--", from: index) {
            if hasPrefix(units, at: dashes + 2, ">") {
                return dashes + 3
            }
            if hasPrefix(units, at: dashes + 2, "!>") {
                return dashes + 4
            }
            index = dashes + 1
        }
        return nil
    }

    /// Index just past the `>` closing the tag that starts before `from`; quotes only open after `=`.
    private static func htmlTagEnd(_ units: [UInt16], from: Int) -> Int {
        var quote: UInt16?
        var expectValue = false
        var index = from
        while index < units.count {
            let unit = units[index]
            if let open = quote {
                if unit == open {
                    quote = nil
                }
            } else if unit == greaterThan {
                return index + 1
            } else if unit == equals {
                expectValue = true
            } else if expectValue && (unit == doubleQuote || unit == singleQuote) {
                quote = unit
                expectValue = false
            } else if !isHtmlWhitespace(unit) {
                expectValue = false
            }
            index += 1
        }
        return units.count
    }

    /// Like the HTML parser, a trailing "/" does not make `<script/>` self-closing.
    private static func rawTextElementName(_ units: [UInt16], tagStart: Int, tagEnd: Int) -> String? {
        for name in rawTextElements {
            let nameEnd = tagStart + 1 + name.utf16.count
            guard nameEnd < tagEnd, hasPrefix(units, at: tagStart + 1, name, caseInsensitive: true) else {
                continue
            }
            let after = units[nameEnd]
            if isHtmlWhitespace(after) || after == slash || after == greaterThan {
                return name
            }
        }
        return nil
    }

    /// Start of the `</name` end tag (name complete, then whitespace, `/` or `>`), or the text end.
    private static func indexOfEndTag(_ units: [UInt16], name: String, from: Int) -> Int {
        var index = from
        while let at = find(units, "</", from: index) {
            let nameEnd = at + 2 + name.utf16.count
            if nameEnd < units.count, hasPrefix(units, at: at + 2, name, caseInsensitive: true) {
                let after = units[nameEnd]
                if isHtmlWhitespace(after) || after == slash || after == greaterThan {
                    return at
                }
            }
            index = at + 2
        }
        return units.count
    }
}

// MARK: - HTML attribute values and Subresource Integrity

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

    private static let unquotedAttributeValue = #"[^\s"'>][^\s>]*"#
    /// `<script src>` and `<link href>` start tags (group 1: tag name, group 2: attributes), whose `integrity`
    /// metadata is checked against the installed file.
    private static let sriTagPattern = #"<(script|link)((?:\s+[\w:.@-]+(?:\s*=\s*(?:"[^"]*"|'[^']*'|"#
        + unquotedAttributeValue + #"))?)*)\s*/?>"#
    /// One attribute of a start tag: name (1) and value, double quoted (2), single quoted (3) or unquoted (4).
    private static let tagAttributePattern = #"\s+([\w:.@-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|("#
        + unquotedAttributeValue + #")))?"#
    /// Hash algorithms of integrity metadata, weakest first (the browser only checks the strongest one present).
    private static let sriAlgorithms = ["sha256", "sha384", "sha512"]

    /// Subresource Integrity of an HTML document: the `integrity` of each `<script src>` / `<link href>` whose installed
    /// file differs from the fetched one (`changedBytes` non-nil, e.g. URLs rewritten inside it) is replaced by a
    /// digest of the installed bytes, with the strongest algorithm of the original metadata. Integrity of unchanged
    /// files, and metadata without a supported algorithm (which the browser does not check), is kept.
    static func updateSubresourceIntegrity(
        _ html: String,
        baseUrl: URL,
        rootUrl: URL,
        changedBytes: (URL) throws -> Data?
    ) rethrows -> String {
        guard html.lowercased().contains("integrity"),
              let tagRegex = try? NSRegularExpression(pattern: sriTagPattern, options: [.caseInsensitive]),
              let attributeRegex = try? NSRegularExpression(pattern: tagAttributePattern) else {
            return html
        }
        let source = html as NSString
        let mutable = NSMutableString(string: html)
        let tags = tagRegex.matches(in: html, options: [], range: NSRange(location: 0, length: source.length))
        // Replace from the end so earlier ranges stay valid.
        for tag in tags.reversed() {
            let urlAttribute = source.substring(with: tag.range(at: 1)).lowercased() == "script" ? "src" : "href"
            var url: String?
            var integrity: (value: String, range: NSRange)?
            var seen = Set<String>()
            for attribute in attributeRegex.matches(in: html, options: [], range: tag.range(at: 2)) {
                let name = source.substring(with: attribute.range(at: 1)).lowercased()
                // Like the HTML parser, only the first of duplicated attributes counts.
                guard seen.insert(name).inserted,
                      let range = (2...4).map({ attribute.range(at: $0) }).first(where: { $0.location != NSNotFound }) else {
                    continue
                }
                if name == urlAttribute {
                    url = decodeHtmlAttribute(source.substring(with: range))
                } else if name == "integrity" {
                    integrity = (source.substring(with: range), range)
                }
            }
            guard let url, let integrity,
                  let resolved = sameOriginUrl(url, baseUrl: baseUrl, rootUrl: rootUrl),
                  let installed = try changedBytes(resolved),
                  let updated = integrityFor(integrity.value, data: installed) else {
                continue
            }
            mutable.replaceCharacters(in: integrity.range, with: updated)
        }
        return mutable as String
    }

    /// `<alg>-<base64 digest>` of `data` with the strongest supported algorithm of `metadata`, or nil.
    static func integrityFor(_ metadata: String, data: Data) -> String? {
        var strongest = -1
        for token in decodeHtmlAttribute(metadata).split(whereSeparator: { $0.isWhitespace }) {
            guard let dash = token.firstIndex(of: "-"), dash != token.startIndex,
                  let index = sriAlgorithms.firstIndex(of: token[..<dash].lowercased()) else {
                continue
            }
            strongest = max(strongest, index)
        }
        switch strongest {
        case 0:
            return "sha256-" + Data(SHA256.hash(data: data)).base64EncodedString()
        case 1:
            return "sha384-" + Data(SHA384.hash(data: data)).base64EncodedString()
        case 2:
            return "sha512-" + Data(SHA512.hash(data: data)).base64EncodedString()
        default:
            return nil
        }
    }
}
