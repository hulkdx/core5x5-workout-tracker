import XCTest

/// Keeps XCTest from silently passing when the native hitch collector returns no data.
/// The UI benchmark is the only caller; recording remains owned by XCTHitchMetric.
final class RequiredHitchMetric: NSObject, XCTMetric {
    private let metric: XCTMetric

    init(_ metric: XCTMetric) {
        self.metric = metric
    }

    func copy(with zone: NSZone? = nil) -> Any {
        // XCTest requires an independent XCTMetric copy for each iteration.
        RequiredHitchMetric(metric.copy(with: zone) as! XCTMetric)
    }

    func willBeginMeasuring() {
        metric.willBeginMeasuring?()
    }

    func didStopMeasuring() {
        metric.didStopMeasuring?()
    }

    func reportMeasurements(
        from startTime: XCTPerformanceMeasurementTimestamp,
        to endTime: XCTPerformanceMeasurementTimestamp
    ) throws -> [XCTPerformanceMeasurement] {
        let measurements = try metric.reportMeasurements(from: startTime, to: endTime)
        guard !measurements.isEmpty else { throw MissingHitchMeasurements() }
        return measurements
    }
}

struct MissingHitchMeasurements: LocalizedError {
    var errorDescription: String? {
        "XCTHitchMetric returned no measurements. Verify collection on a physical iPhone with Instruments; an empty result is not zero hitches."
    }
}
