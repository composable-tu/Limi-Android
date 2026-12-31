package personal.limi.tear

import dev.tear.host.serveTests

/**
 * Entry point for Anomaly Tear's host protocol v4 (`TEAR_CHANNEL_FDS`, `TEAR_SOCKET`, or stdio).
 *
 * Build the launcher with `./gradlew :shared:prepareTearHost`, then run: `tear test --host
 * shared/build/tear-host/limi-tear-host --runs 200`
 */
fun main() {
  serveTests(LimiRulePipelineTearTest())
}
