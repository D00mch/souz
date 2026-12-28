# Process shutdown

## Invariants

Desktop shutdown has one coroutine-coordinated completion shared by concurrent and repeated callers. Once a caller owns shutdown, the body is non-cancellable. It cancels and joins application work before closing the local runtime, MCP manager, Telegram bot controller, Telegram client, shared provider clients, Giga client, and shutdown observer in order. Close failures are accumulated in execution order.

Telegram uses the application job for background work. Cancelling it before closing the client and its factory prevents authorization callbacks from restarting TDLib during shutdown. Closing the native client preserves the saved session.

`AutoCloseable.close()` is only a blocking adapter for process and UI boundaries that cannot call the suspending API.

## Windows window and relaunch

The Windows main window uses native caption controls and closes through the desktop shutdown owner. macOS Input Monitoring prompts run only on hosts that support them. A source launch on Windows relaunches the JVM through a temporary Java argument file to keep large classpaths within the process command limit. The new process removes the file after loading its launch arguments.

## Verification

Run `./gradlew :desktopApp:test --tests 'ru.souz.DesktopProcessResourcesTest'` and cover ordering, repeated shutdown, and failure aggregation.
