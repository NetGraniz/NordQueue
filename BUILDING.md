# Building NordQueue

Requirements:

- JDK 25
- Maven 3.9+

Run:

```powershell
.\build.ps1 -MavenCommand "C:\path\to\mvn.cmd"
```

The script runs `mvn clean verify`, checks the exact shaded release JAR, and validates `velocity-plugin.json`. The production artifact is `target/NordQueue-2.0.9.jar`.

## GitHub Actions

Pushes to `main` and manual runs build and verify the project. Download the binaries and `SHA256SUMS.txt` from the Actions run for seven days.

To publish, push a new tag `vX.Y.Z` matching the root `pom.xml` version. Only a tag push creates a GitHub Release, after the build and checksum verification succeed. Existing releases are never overwritten.
