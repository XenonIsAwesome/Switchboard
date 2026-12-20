# Decisions

- Extra harness logos supplied by the owner (codex, antigravity) are bundled beside claude-code and opencode, keyed by harness ID; the spec's two are required, extras cost nothing.
- Two opencode logo variants supplied (dark and light backgrounds); the app is dark-themed, so the variant drawn for dark backgrounds is the default.
- google-services.json is kept out of git (.gitignore); CI builds use a placeholder when it is absent, so debug builds work without Firebase.
- Until the Firebase service-account key arrives, the server runs with FCM_MODE=fake and the app uses the debug push injector.
