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

    /// Ranges (UTF-16) of the real start tags of an HTML document, in order: the markup tokens `stripHtmlComments`
    /// keeps. Comments, end tags, `<!doctype>`, and the text of raw text elements (`<script>`, `<style>`,
    /// `<textarea>`, ...) are not start tags, even when they contain tag-like text.
    static func htmlStartTagRanges(_ html: String) -> [NSRange] {
        let units = Array(html.utf16)
        let count = units.count
        var result: [NSRange] = []
        var index = 0
        while index < count {
            guard units[index] == lessThan, index + 1 < count else {
                index += 1
                continue
            }
            if hasPrefix(units, at: index, "<!--") {
                if hasPrefix(units, at: index, "<!-->") {
                    index += 5
                    continue
                }
                if hasPrefix(units, at: index, "<!--->") {
                    index += 6
                    continue
                }
                guard let end = commentEnd(units, from: index + 4) else {
                    break
                }
                index = end
                continue
            }
            let next = units[index + 1]
            guard isAsciiLetter(next) || next == slash || next == bang || next == question else {
                index += 1
                continue
            }
            let tagEnd = htmlTagEnd(units, from: index + 1)
            if isAsciiLetter(next) {
                result.append(NSRange(location: index, length: tagEnd - index))
            }
            let rawText = rawTextElementName(units, tagStart: index, tagEnd: tagEnd)
            index = tagEnd
            if let rawText {
                index = indexOfEndTag(units, name: rawText, from: index)
            }
        }
        return result
    }
}
