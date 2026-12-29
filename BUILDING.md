# Building NordQueue

Requirements:

- JDK 25
- Maven 3.9+

Run:

```powershell
.\build.ps1 -MavenCommand "C:\path\to\mvn.cmd"
```

The script runs `mvn clean verify`, checks the exact shaded release JAR, and validates `velocity-plugin.json`. The production artifact is `target/NordQueue-2.0.10.jar`.

## GitHub Actions

Pushes to `main` and manual runs build and verify the project. Download the binaries and `SHA256SUMS.txt` from the Actions run for seven days.

Increase the root `pom.xml` version (X.Y.Z) and push to `main` to publish automatically. CI compares the version with the commit before the entire push. After a successful build and checksum verification, it tags the tested commit as `vX.Y.Z` and publishes a GitHub Release.

Unchanged or lower versions and manual builds do not publish. You can still push a matching version tag manually. Existing tags and releases are never overwritten.
