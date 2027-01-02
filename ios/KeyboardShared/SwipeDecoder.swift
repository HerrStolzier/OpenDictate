import Foundation

/// Pure-Swift offline German QWERTZ Swipe / Glide Typing decoder.
///
/// Implements a Bayesian SHARK2 + Elastic Monotonic Waypoint (DTW) + Corner-Coverage
/// + Unit-Direction-Vector decoder (~1 ms on Apple Silicon, zero network calls):
/// - Radius-based start/end key neighborhood on the 11-column German QWERTZ grid
/// - Squared Gaussian geometric error (robust to thumb jitter, rejects wrong turns)
/// - Elastic monotonic waypoint alignment (immune to speed variations & curved corners)
/// - High-curvature corner coverage (prevents short words from matching multi-turn paths)
/// - Unigram + bigram (`previousWord`) + personal vocabulary (`ownWords`) prior
struct SwipeDecoder: Sendable {
    struct TracePoint: Equatable, Sendable {
        var col: Double
        var row: Double
    }

    var frequency = WordFrequency()

    private static let targetSamples = 24
    private static let rowWeight = 1.15
    private static let minPathLength = 0.75
    private static let endpointKeyRadius = 1.55
    private static let maxCandidates = 560
    private static let maxEndpointSq = 2.9
    private static let maxWaypointSq = 2.6
    private static let maxCornerSq = 3.2
    private static let inf = 1e9
    private static let allKeys = Array("qwertzuiopüasdfghjklöäyxcvbnmß")

    /// Decodes a swipe trace in QWERTZ grid coordinates (`col in 0..10.5`, `row in 0..2.0`)
    /// into up to `maxResults` ranked German candidate words.
    func decode(
        points: [TracePoint],
        previousWord: String? = nil,
        maxResults: Int = 3,
        ownWords: Set<String> = [],
        blockedWords: Set<String> = []
    ) -> [String] {
        guard points.count >= 2, !frequency.isEmpty || !ownWords.isEmpty else { return [] }
        let pathLen = Self.polylineLength(points)
        guard pathLen >= Self.minPathLength else { return [] }

        let resampled = Self.resample(points, count: Self.targetSamples)
        guard let startPt = resampled.first, let endPt = resampled.last else { return [] }
        let resDirs = Self.unitDirs(resampled)
        let corners = Self.detectCorners(resampled)

        let startKeys = Self.nearestKeysWithinRadius(startPt, radius: Self.endpointKeyRadius, maxKeys: 6)
        let endKeys = Self.nearestKeysWithinRadius(endPt, radius: Self.endpointKeyRadius, maxKeys: 6)
        guard !startKeys.isEmpty, !endKeys.isEmpty else { return [] }

        let minLen = max(2, Int(pathLen / 6.5))
        let maxLen = min(22, max(6, Int(pathLen * 2.6) + 5))

        var candidates: [String] = []
        candidates.reserveCapacity(Self.maxCandidates + 16)
        var seenCand: Set<String> = []

        if !frequency.isEmpty {
            for word in frequency.swipeCandidates(
                startKeys: startKeys,
                endKeys: endKeys,
                minLen: minLen,
                maxLen: maxLen,
                maxResults: Self.maxCandidates)
            {
                if seenCand.insert(word).inserted { candidates.append(word) }
            }
        }
        if !ownWords.isEmpty {
            let startBases = Set(startKeys.map(Autocorrect.foldBase))
            let endBases = Set(endKeys.map(Autocorrect.foldBase))
            for own in ownWords {
                guard own.count >= minLen, own.count <= maxLen, own.allSatisfy(\.isLetter),
                    let first = own.first, let last = own.last
                else { continue }
                if startBases.contains(Autocorrect.foldBase(first)),
                    endBases.contains(Autocorrect.foldBase(last)),
                    seenCand.insert(own).inserted
                {
                    candidates.append(own)
                }
            }
        }
        guard !candidates.isEmpty else { return [] }

        let ownLower = Set(ownWords.map { $0.lowercased() })
        var prevDp = [Double](repeating: Self.inf, count: Self.targetSamples)
        var currDp = [Double](repeating: Self.inf, count: Self.targetSamples)
        var scored: [(word: String, score: Double)] = []
        scored.reserveCapacity(64)

        for word in candidates {
            let low = word.lowercased()
            if !blockedWords.isEmpty, blockedWords.contains(low) { continue }
            let waypoints = Self.wordWaypoints(word)
            guard waypoints.count >= 2, let firstWp = waypoints.first, let lastWp = waypoints.last else { continue }

            let sp2 = Self.sqDist(startPt, firstWp)
            let ep2 = Self.sqDist(endPt, lastWp)
            if sp2 > Self.maxEndpointSq || ep2 > Self.maxEndpointSq { continue }

            let wpSq = Self.elasticWaypointSqCost(
                trace: resampled, waypoints: waypoints, prev: &prevDp, curr: &currDp)
            if wpSq > Self.maxWaypointSq { continue }

            let cornerSq = Self.cornerCoverageSqCost(corners: corners, waypoints: waypoints)
            if cornerSq > Self.maxCornerSq { continue }

            let ideal = Self.resample(waypoints, count: Self.targetSamples)
            var locSq = 0.0
            for i in 0..<Self.targetSamples {
                locSq += Self.sqDist(resampled[i], ideal[i])
            }
            locSq /= Double(Self.targetSamples)

            let dirErr = Self.directionError(userDirs: resDirs, idealPts: ideal)
            let idealLen = Self.polylineLength(waypoints)
            let lenDiff = (idealLen - pathLen) / max(max(idealLen, pathLen), 1.0)
            let lenErr = lenDiff * lenDiff

            let geomNll =
                1.65 * wpSq
                + 1.35 * cornerSq
                + 0.95 * locSq
                + 1.40 * dirErr
                + 1.40 * (sp2 + ep2)
                + 1.45 * lenErr

            let count = max(frequency.count(word), ownLower.contains(low) ? 2_500 : 1)
            let pair =
                if let previousWord, !previousWord.isEmpty {
                    frequency.pairCount(word, after: previousWord)
                } else {
                    0
                }
            let lmPrior = 0.17 * log(1.0 + Double(count)) + 0.18 * log(1.0 + Double(pair))
            scored.append((word, geomNll - lmPrior))
        }

        guard !scored.isEmpty else { return [] }
        scored.sort { $0.score < $1.score }

        var out: [String] = []
        out.reserveCapacity(maxResults)
        var seenLower: Set<String> = []
        for item in scored {
            if seenLower.insert(item.word.lowercased()).inserted {
                out.append(item.word)
                if out.count >= maxResults { break }
            }
        }
        return out
    }

    private static func sqDist(_ a: TracePoint, _ b: TracePoint) -> Double {
        let dx = a.col - b.col
        let dy = (a.row - b.row) * rowWeight
        return dx * dx + dy * dy
    }

    private static func wordWaypoints(_ word: String) -> [TracePoint] {
        var pts: [TracePoint] = []
        pts.reserveCapacity(word.count)
        for ch in word {
            guard let pos = Autocorrect.keyPosition(ch) else { continue }
            let pt = TracePoint(col: pos.col, row: pos.row)
            if pts.last != pt {
                pts.append(pt)
            }
        }
        return pts
    }

    private static func elasticWaypointSqCost(
        trace: [TracePoint],
        waypoints: [TracePoint],
        prev: inout [Double],
        curr: inout [Double]
    ) -> Double {
        let n = trace.count
        let m = waypoints.count
        for j in 0..<n { prev[j] = inf }
        let w0 = waypoints[0]
        prev[0] = sqDist(trace[0], w0)
        if n > 1 {
            prev[1] = sqDist(trace[1], w0) + 0.08
        }
        for i in 1..<m {
            let wp = waypoints[i]
            var runningMin = inf
            for j in 0..<n {
                if prev[j] < runningMin { runningMin = prev[j] }
                curr[j] = runningMin < inf ? runningMin + sqDist(trace[j], wp) : inf
            }
            swap(&prev, &curr)
        }
        var best = prev[n - 1]
        if n > 1, prev[n - 2] + 0.08 < best {
            best = prev[n - 2] + 0.08
        }
        return best / Double(m)
    }

    private static func cornerCoverageSqCost(corners: [TracePoint], waypoints: [TracePoint]) -> Double {
        guard !corners.isEmpty else { return 0 }
        var total = 0.0
        for c in corners {
            var best = inf
            for w in waypoints {
                let d2 = sqDist(c, w)
                if d2 < best { best = d2 }
            }
            total += best
        }
        return total / Double(corners.count)
    }

    private static func detectCorners(_ pts: [TracePoint]) -> [TracePoint] {
        guard let first = pts.first, let last = pts.last else { return [] }
        let n = pts.count
        var corners: [TracePoint] = [first]
        if n >= 5 {
            for i in 2..<(n - 2) {
                let vx1 = pts[i].col - pts[i - 2].col
                let vy1 = pts[i].row - pts[i - 2].row
                let vx2 = pts[i + 2].col - pts[i].col
                let vy2 = pts[i + 2].row - pts[i].row
                let l1 = hypot(vx1, vy1)
                let l2 = hypot(vx2, vy2)
                if l1 > 0.15, l2 > 0.15 {
                    let cosA = (vx1 * vx2 + vy1 * vy2) / (l1 * l2)
                    if cosA < 0.50, let prevCorner = corners.last,
                        hypot(pts[i].col - prevCorner.col, pts[i].row - prevCorner.row) > 0.55
                    {
                        corners.append(pts[i])
                    }
                }
            }
        }
        corners.append(last)
        return corners
    }

    private static func unitDirs(_ pts: [TracePoint]) -> [Double] {
        let count = max(0, pts.count - 1)
        var out = [Double](repeating: 0, count: count * 2)
        for i in 0..<count {
            let dx = pts[i + 1].col - pts[i].col
            let dy = pts[i + 1].row - pts[i].row
            let l = hypot(dx, dy)
            if l > 1e-5 {
                out[i * 2] = dx / l
                out[i * 2 + 1] = dy / l
            }
        }
        return out
    }

    private static func directionError(userDirs: [Double], idealPts: [TracePoint]) -> Double {
        let count = idealPts.count - 1
        guard count > 0 else { return 0 }
        var sum = 0.0
        for i in 0..<count {
            let dx = idealPts[i + 1].col - idealPts[i].col
            let dy = idealPts[i + 1].row - idealPts[i].row
            let l = hypot(dx, dy)
            let ix = l > 1e-5 ? dx / l : 0
            let iy = l > 1e-5 ? dy / l : 0
            let dot = userDirs[i * 2] * ix + userDirs[i * 2 + 1] * iy
            sum += 1.0 - dot
        }
        return sum / Double(count)
    }

    private static func nearestKeysWithinRadius(_ pt: TracePoint, radius: Double, maxKeys: Int) -> [Character] {
        let scored = allKeys.compactMap { ch -> (Character, Double)? in
            guard let pos = Autocorrect.keyPosition(ch) else { return nil }
            return (ch, hypot(pt.col - pos.col, (pt.row - pos.row) * rowWeight))
        }.sorted { $0.1 < $1.1 }
        let within = scored.prefix(maxKeys).filter { $0.1 <= radius }.map(\.0)
        return within.count >= 3 ? within : scored.prefix(3).map(\.0)
    }

    static func polylineLength(_ pts: [TracePoint]) -> Double {
        guard pts.count >= 2 else { return 0 }
        var total = 0.0
        for i in 1..<pts.count {
            total += hypot(pts[i].col - pts[i - 1].col, pts[i].row - pts[i - 1].row)
        }
        return total
    }

    private static func resample(_ pts: [TracePoint], count n: Int) -> [TracePoint] {
        guard let first = pts.first, let last = pts.last, pts.count > 1 else {
            return Array(repeating: pts.first ?? TracePoint(col: 0, row: 0), count: n)
        }
        let totalLen = polylineLength(pts)
        guard totalLen > 1e-6 else { return Array(repeating: first, count: n) }
        let step = totalLen / Double(n - 1)
        var out: [TracePoint] = [first]
        out.reserveCapacity(n)

        var accum = 0.0
        var i = 1
        var prev = pts[0]
        while i < pts.count && out.count < n - 1 {
            let curr = pts[i]
            let seg = hypot(curr.col - prev.col, curr.row - prev.row)
            if accum + seg >= step, seg > 1e-6 {
                let t = (step - accum) / seg
                let interp = TracePoint(
                    col: prev.col + t * (curr.col - prev.col),
                    row: prev.row + t * (curr.row - prev.row))
                out.append(interp)
                prev = interp
                accum = 0
            } else {
                accum += seg
                prev = curr
                i += 1
            }
        }
        while out.count < n { out.append(last) }
        return out
    }
}
