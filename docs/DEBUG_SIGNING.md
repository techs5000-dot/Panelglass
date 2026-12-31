# Fixed debug signing for CI builds

GitHub Actions runners are ephemeral, so Android's default debug key is regenerated on every
run. Each CI debug APK then has a different signature and Android refuses to install it over
the previous debug build ("package conflicts with an existing package"); uninstalling first
deletes the debug app's data, including downloaded on-device models.

`app/build.gradle.kts` therefore signs the debug build with a fixed keystore when these
environment variables are set (and falls back to the platform default when they are not):

- `PANELGLASS_DEBUG_KEYSTORE_FILE` — path to the keystore file on the runner
- `PANELGLASS_DEBUG_KEYSTORE_PASSWORD`
- `PANELGLASS_DEBUG_KEY_ALIAS`
- `PANELGLASS_DEBUG_KEY_PASSWORD`

The keystore itself is never committed. It lives in the repository's Actions secrets:

- `PANELGLASS_DEBUG_KEYSTORE_BASE64` — the keystore file, base64-encoded
- `PANELGLASS_DEBUG_KEYSTORE_PASSWORD`
- `PANELGLASS_DEBUG_KEY_ALIAS`
- `PANELGLASS_DEBUG_KEY_PASSWORD`

## One-time setup (repository owner)

1. Settings → Secrets and variables → Actions → New repository secret, for each of the four
   secrets above.
2. In `.github/workflows/ci.yml`, before the "Debug build" step, add:

   ```yaml
      - name: Restore debug keystore
        env:
          DEBUG_KEYSTORE_BASE64: ${{ secrets.PANELGLASS_DEBUG_KEYSTORE_BASE64 }}
        run: |
          if [ -n "$DEBUG_KEYSTORE_BASE64" ]; then
            printf '%s' "$DEBUG_KEYSTORE_BASE64" | base64 -d > "$RUNNER_TEMP/debug.keystore"
            echo "PANELGLASS_DEBUG_KEYSTORE_FILE=$RUNNER_TEMP/debug.keystore" >> "$GITHUB_ENV"
          fi
   ```

   and give the "Debug build" step the password/alias environment:

   ```yaml
      - name: Debug build
        if: steps.tests.outcome == 'success'
        env:
          PANELGLASS_DEBUG_KEYSTORE_PASSWORD: ${{ secrets.PANELGLASS_DEBUG_KEYSTORE_PASSWORD }}
          PANELGLASS_DEBUG_KEY_ALIAS: ${{ secrets.PANELGLASS_DEBUG_KEY_ALIAS }}
          PANELGLASS_DEBUG_KEY_PASSWORD: ${{ secrets.PANELGLASS_DEBUG_KEY_PASSWORD }}
        run: ./gradlew assembleDebug --no-configuration-cache
   ```

3. The first build signed with the fixed key will not install over a debug build signed with
   a runner's temporary key; that one last uninstall is unavoidable. Every debug build after
   it updates in place and keeps the app's data and downloaded models.

Verify a build's signing certificate with `apksigner verify --print-certs` (Android SDK
build-tools) and compare the SHA-256 digest across two CI runs; it must be identical.
