import XCTest

final class RequiredHitchMetricTests: XCTestCase {
    func testForwardsRecordingLifecycle() {
        let nativeMetric = RecordedMetric([])
        let metric = RequiredHitchMetric(nativeMetric)
        metric.willBeginMeasuring()
        metric.didStopMeasuring()
        XCTAssertEqual(nativeMetric.recordingEvents, ["begin", "stop"])
    }

    func testRejectsMissingMeasurements() {
        let metric = RequiredHitchMetric(RecordedMetric([]))
        XCTAssertThrowsError(try metric.reportMeasurements(
            from: XCTPerformanceMeasurementTimestamp(), to: XCTPerformanceMeasurementTimestamp()
        )) { error in
            XCTAssertTrue(error is MissingHitchMeasurements)
        }
    }

    func testCopyPreservesARecordedZeroWithoutInventingMeasurements() throws {
        let measurement = XCTPerformanceMeasurement(
            identifier: "hitch-count", displayName: "Hitch Count", doubleValue: 0, unitSymbol: "count"
        )
        let original = RequiredHitchMetric(RecordedMetric([measurement]))
        let copy = try XCTUnwrap(original.copy() as? RequiredHitchMetric)
        XCTAssertFalse(copy === original)
        let values = try copy.reportMeasurements(
            from: XCTPerformanceMeasurementTimestamp(), to: XCTPerformanceMeasurementTimestamp()
        )
        XCTAssertEqual(values.count, 1)
        XCTAssertTrue(values.first === measurement)
    }
}

private final class RecordedMetric: NSObject, XCTMetric {
    private let measurements: [XCTPerformanceMeasurement]
    private(set) var recordingEvents: [String] = []

    init(_ measurements: [XCTPerformanceMeasurement]) {
        self.measurements = measurements
    }

    func copy(with zone: NSZone? = nil) -> Any {
        RecordedMetric(measurements)
    }

    func willBeginMeasuring() {
        recordingEvents.append("begin")
    }

    func didStopMeasuring() {
        recordingEvents.append("stop")
    }

    func reportMeasurements(
        from startTime: XCTPerformanceMeasurementTimestamp,
        to endTime: XCTPerformanceMeasurementTimestamp
    ) throws -> [XCTPerformanceMeasurement] {
        measurements
    }
}
