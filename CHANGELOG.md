# Sendrealm Android SDK Changelog

## 0.2.0 - 2026-12-13

- Register for data-only pushes without a notification prompt using `setRegisterForDataOnlyPush(true)`.
- Receive `event.payload.data` through `addSilentNotificationListener` without posting a notification. The overload accepting a context tracks foreground state from app startup.
- Respect opt-outs across token changes, restarts and retries. Stop logging payloads and registration tokens.

## 0.1.3 - 2026-07-15

### Changed
- Added regression coverage confirming plain data-only notifications queue delivery and background receipt events.
- Made the demo API base URL configurable for local push API testing.

## 0.1.2 - 2026-07-02

### Changed
- Increase native pending queue retention from 100 to 1000 items.

## 0.1.1 - 2026-06-28

### Changed
- Point README users to the public Sendrealm docs.
- Update the reported SDK version.

## 0.1.0 - 2026-06-28

### Added
- Initial Android Kotlin SDK with push registration, token refresh, SDK state, event tracking, deep/external link handling, offline queues, notification channel management, and ProGuard/R8 rules.

### Migration Notes
- This is the first public Android SDK baseline.
