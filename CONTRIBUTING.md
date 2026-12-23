# Contributing to FALCON

Thank you for your interest in improving **FALCON**!

## How You Can Help
- **Report Bugs:** Open a Bug Report with Android version, app version (`v6.5.6`), reproduction steps, and sanitized logs (never include private cookies or account tokens).
- **Suggest Features:** Open a Feature Request describing the user problem and proposed workflow.
- **Submit Pull Requests:**
  1. Fork the repository and create a descriptive branch (`fix/fb-story-parser` or `feat/subtitle-font`).
  2. Keep changes focused and modular.
  3. Add or update JUnit tests under `app/src/test/`.
  4. Verify `./gradlew testDebugUnitTest` and `./gradlew assembleDebug` pass cleanly.
  5. Open a Pull Request summarizing what changed and how it was tested.

## Security & Licensing Rules
- Never commit `.jks`, `.keystore`, `keystore.properties`, `local.properties`, cookies, API keys, or personal banking details.
- All contributions are licensed under the repository's **GNU GPLv3** license.
