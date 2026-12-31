/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

//
//  DelayCondition.swift
//  Plugin
//
//  Created by Luca Peruzzo on 12/09/22.
//  Copyright © 2022 Capgo. All rights reserved.
//

import Foundation

private func parseDelayUntilNext(_ value: String) -> DelayUntilNext? {
    switch value {
    case "background": return .background
    case "kill": return .kill
    case "nativeVersion": return .nativeVersion
    case "date": return .date
    default:
        return nil
    }
}

@objc public class DelayCondition: NSObject, Decodable, Encodable {
    private let kind: DelayUntilNext?
    private let rawKind: String
    private let value: String?

    static func parseKind(_ value: String) -> DelayUntilNext? {
        return parseDelayUntilNext(value)
    }

    convenience init?(validatedKind kind: String, value: String?) {
        guard let parsed = parseDelayUntilNext(kind) else {
            return nil
        }
        self.init(kind: parsed, value: value)
    }

    init(kind: String, value: String?) {
        self.kind = parseDelayUntilNext(kind)
        self.rawKind = kind
        self.value = value
    }

    init(kind: DelayUntilNext, value: String?) {
        self.kind = kind
        self.rawKind = kind.description
        self.value = value
    }

    public required init(from decoder: Decoder) throws {
        let values: KeyedDecodingContainer<DelayCondition.CodingKeys> = try decoder.container(keyedBy: CodingKeys.self)
        if let stringKind = try? values.decode(String.self, forKey: .kind) {
            kind = parseDelayUntilNext(stringKind)
            rawKind = stringKind
        } else {
            // Backward compatibility with legacy keyed-enum JSON (e.g. {"kind":{"background":{}}}).
            let decodedKind = try values.decode(DelayUntilNext.self, forKey: .kind)
            kind = decodedKind
            rawKind = decodedKind.description
        }
        value = try values.decodeIfPresent(String.self, forKey: .value)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(getKind(), forKey: .kind)
        try container.encodeIfPresent(value, forKey: .value)
    }

    enum CodingKeys: String, CodingKey {
        case kind, value
    }

    public func getKind() -> String {
        return self.kind?.description ?? self.rawKind
    }

    public func getValue() -> String? {
        return self.value
    }

    public func toJSON() -> [String: String] {
        return [
            "kind": self.getKind(),
            "value": self.getValue() ?? ""
        ]
    }

    public static func == (lhs: DelayCondition, rhs: DelayCondition) -> Bool {
        return lhs.getKind() == rhs.getKind() && lhs.getValue() == rhs.getValue()
    }

    public func toString() -> String {
        return "{ \"kind\": \"\(self.getKind())\", \"value\": \"\(self.getValue() ?? "")\"}"
    }

}
