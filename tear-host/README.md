# tear-host

Vendored Kotlin/JVM host runtime (`dev.tear.host`, protocol v4) from
[anomalyco/tear](https://github.com/anomalyco/tear) (`v0.4.0`, MIT License).

Because `anomalyco/tear` does not yet publish `dev.tear:tear-host` to Maven Central, the
zero-dependency Kotlin sources (`kotlin-stdlib` only) are vendored here so Tear model tests in
`:shared` compile and run directly from a clean Git checkout.

## Running Tear model tests

1. Build the host launcher script:
   ```sh
   ./gradlew :shared:prepareTearHost
   ```
2. Run Tear against the host (requires `tear` CLI, e.g. `npm i -g @anomaly/tear` or GitHub release):
   ```sh
   tear test --host shared/build/tear-host/limi-tear-host --runs 200
   ```
3. Verify the planted-bug check shrinks and produces a replay token:
   ```sh
   tear test --host shared/build/tear-host/limi-tear-host --plant-bug
   ```
4. Unit-level protocol smoke tests also run automatically inside Gradle:
   ```sh
   ./gradlew :shared:testAndroidHostTest
   ```
