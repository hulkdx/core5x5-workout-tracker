require "xcodeproj"

# Generate a separate UI test runner for the installed Release application.
output = ARGV.fetch(0)
project = Xcodeproj::Project.new(output)
# XCTHitchMetric is available starting with iOS 26.
target = project.new_target(:ui_test_bundle, "Core5x5PerformanceTests", :ios, "26.0")
%w[HistorySwipePerformanceTests.swift RequiredHitchMetric.swift RequiredHitchMetricTests.swift].each do |filename|
  source = project.main_group.new_file(File.expand_path(filename, __dir__))
  target.source_build_phase.add_file_reference(source)
end
target.build_configurations.each do |configuration|
  settings = configuration.build_settings
  settings["PRODUCT_BUNDLE_IDENTIFIER"] = "com.hulkdx.core5x5.performance.tests"
  settings["GENERATE_INFOPLIST_FILE"] = "YES"
  settings["SWIFT_VERSION"] = "5.0"
  settings["TARGETED_DEVICE_FAMILY"] = "1,2"
  settings["CODE_SIGN_STYLE"] = "Automatic"
end
project.save
scheme = Xcodeproj::XCScheme.new
scheme.add_build_target(target)
scheme.add_test_target(target)
scheme.save_as(project.path, "Core5x5PerformanceTests")
