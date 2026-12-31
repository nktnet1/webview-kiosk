# Management and Lock Task device validation

The automated `ProfileOwnerManagementTest` uses Android 9, 10, 11, 13, and 17
Robolectric runtimes with injected service permission failures and a fake
Dhizuku transport. Tests exercise the production manager, permission callbacks,
allowlist edits, feature dependencies, and locking utilities. A separate
compatibility suite runs on Android 6, 7, 8, and 8.1 runtimes.
The Dhizuku tests also run on Android 5.0 and 5.1 Robolectric runtimes.
The recording activity does not emulate
ActivityTaskManager. Provisioning-result tests verify fully
managed mode selection and cancellation of unsupported work-profile-only flows
on Android 10, 13, and 17.

`AuthenticationManagerTest` exercises system-success callbacks on Android 9–11,
including device credentials in a simulated work profile and stale/cancelled
results. Real biometric hardware and work-challenge handling use the device
checks below.

Real provisioning, OEM policy enforcement, affiliation transitions, and Dhizuku
Binder identity forwarding need a device/emulator. Do not describe the following
matrix as passed until it has been run. Use disposable test devices and record
Android version, OEM/build, package source, full user ID, owner component,
Dhizuku version, ADB result, and actual `dumpsys activity` Lock Task state.

| Device/API                              | Cases                                                                           | Expected result                                                                                                                                                                             |
| --------------------------------------- | ------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Android 5–7.1 / 21–25                   | Native Device Owner, pre-existing allowlist, unmanaged app                      | Existing entries survive self-allowlisting if the legacy getter is available, unsupported getter leaves policy untouched. No feature setter calls. Detailed lock state is Unknown on 21–22. |
| Android 8–8.1 / 26–27                   | Native Device Owner, affiliated secondary-user PO, independent PO               | Public package enumeration, affiliated secondary-user policies allowed by Android, independent PO has no assumed Lock Task access, features disabled.                                       |
| Android 9–10 / 28–29                    | Native and Dhizuku Device Owner, native and Dhizuku full-user PO without DO     | Correct source/owner identity, full-user scope through the owner API, packages and features work, external entries preserved.                                                               |
| Android 11–12L / 30–32                  | Same modes, ordinary personal/work-profile copies, affiliated user with DO      | Correct `UserManager` scope, ordinary work-profile policy controls disabled, profile lock cannot be presented as whole-device lock. Advanced activity-start flag is gated to 30+.           |
| Android 13+ / 33+ through target API 37 | Same modes, non-work profile types where available, policy coexistence/conflict | Other profile types are distinguished, denied policy reads/writes are safe, resolved policy and actual allowlisting decide behaviour.                                                       |
| Headless-system-user device             | Foreground full user has an ID other than 0                                     | Detection uses profile APIs, not user-0 identity, ADB enrollment uses the selected full-user ID.                                                                                            |

For each eligible owner mode:

1. Install the intended app variant and provision the native app or Dhizuku with
   the ADB command from the security guide. Check the installed receiver with
   package manager if using a custom build. Verify owner assignment with
   `adb shell dumpsys device_policy`. Test guest users, conflicting ownership,
   and incompatible accounts with standard commands. Check that Android's
   provisioning errors are reported.
2. For Dhizuku, test ungranted, granted, denied, revoked, dead service, resumed
   service, duplicate results, and a late callback after another request/owner
   replaces it. Native ownership must continue to take precedence.
3. Allowlist another installed app and an uninstalled package before opening
   settings. Add/remove a third app. Confirm the original entries survive. Make
   a second policy change while a package dialog is open and repeat the edit.
4. Lock and verify `LOCK_TASK_MODE_LOCKED` / `get_system_info` response
   `data.app.lockState` = `LOCK_TASK`. Remove policy authority or allowlisting
   and verify the reported state is not silently labelled Lock Task. An
   ordinary unmanaged or work-profile app can request pinning. Approve it
   manually and confirm `SCREEN_PINNING`.
5. Toggle Lock Task features. Home must accompany Overview/Notifications, and
   the activity-start restriction must be absent before API 30. Deny a setter
   or revoke permission while a dialog is open: no crash and no false success.
6. Launch another allowlisted app, unlock, and confirm the full package list and
   feature flags are restored. Also test a failed temporary allowlist write.
7. Let an external DPC allowlist Webview Kiosk without Dhizuku permission. Lock,
   launch another permitted app, and unlock without changing the DPC policy.
8. Verify `lock_device` only for a full-user owner declaring force-lock. Ordinary
   work profiles must not expose it as a whole-device command.
9. On a disposable full user, test native ownership transfer and the appropriate
   clear-owner action. Work-profile clear-owner and shared-owner transfer/clear
   must not be offered. A transferred PO must remain a PO.
10. Scan Device Owner QR codes during supported fresh-device provisioning.
    Confirm the QR tool retains its Device Owner form without a management-mode
    selector. Test Google Play, GitHub/F-Droid, and Dhizuku receiver names
    separately for ADB. Confirm standard account/owner restrictions and use the
    selected full-user ID rather than assuming 0.
11. Check the Management heading and readable values in About. Verify the Device
    Policies card separates owner role, Native/Dhizuku source, and user scope.
    Unavailable Lock Task fields must explain the version or permission reason
    in both the list and read-only dialog. Only app restrictions show Restricted.
    Revoke policy access while a feature dialog is open and confirm Save is
    unavailable. Apply an app restriction and confirm it cannot be edited.

Primary references and setup instructions are linked in
`docs/content/docs/activation/` and `docs/content/docs/security.mdx`.

## Managed settings during a running process

Use a disposable, allowlisted kiosk and a test MQTT broker. Keep the app process
alive between the policy change and the next activity launch. A cold start
waits for the first managed settings read and exercises a different path.

For repeatable timing in Robolectric, use the paused main looper and
`BlockingRestrictionsShadow.onRead`. Use separate latches to signal that the
worker has started reading and to release it. Return the new bundle on all
subsequent reads, including the refresh requested on resume. Release the worker
and clear the shadow in teardown.

### Lock on Launch

1. Start with `web_lifecycle.lock_on_launch` set to `false` and wait for that
   value to load. Confirm the app is permitted to enter Lock Task.
2. Change the managed value to `true` and hold the refresh in progress. Create,
   start and resume a new activity in the same process.
3. Release the read. Wait for the new value and owner preparation, then give the
   activity window focus. Verify that the kiosk enters Lock Task before showing
   web content. A package on the allowlist alone does not demonstrate a lock.
4. Repeat with focus arriving before the read completes. Test the reverse
   change as well. A cancelled launch request must not pin the screen.
5. Unlock deliberately and switch focus away and back. The same activity must
   stay unlocked.

### First settings read before activity creation

1. Start a fresh process and hold the first managed settings read after it
   captures Lock on Launch as off. Turn the managed setting on before creating
   the activity. Keep the change notification queued.
2. Create, start, resume and focus the activity. Release the first read and
   return the new setting on subsequent reads. Check the actual Lock Task state
   when the app admits web content, then deliver the notification and check
   again. The kiosk should already be locked at admission.
3. Repeat with the values reversed and verify the kiosk stays unlocked.
   Run an unchanged control with Lock on Launch on.

### Home feature during owner preparation

On Android 9 or later, start with a managed configuration that enables the
Lock Task Home feature. Allowlist the kiosk, clear the system feature flags,
then hold a refresh that disables Home. Start a new activity in the same
process. Record the flags written during owner preparation and after the read
completes. Home must remain off throughout. Checking only the final flags can
miss a temporary change.

### Relaunch while waiting for the device owner

1. On Android 9, enable Lock on Launch and hold the initial owner lookup with
   `BlockingOwnerShadow.onQuery`. Resume the kiosk and give its window focus.
2. Deliver another launch intent to the same activity using `pause()`,
   `newIntent(...)` and `resume()`. Confirm that `hasWindowFocus()` stays true.
   Do not inject another focus callback.
3. Release the lookup. Once the owner and managed settings are ready, verify
   that Lock Task starts and the launch screen clears. If switching focus away
   and back is required to finish launching, the kiosk has stalled.
4. Repeat with a genuine focus loss. Lock Task must wait for focus to return.

### Manual Lock while leaving the kiosk

Disable Lock on Launch. Hold the next owner query while pressing Lock in the
kiosk toolbar. Pause and stop the only activity without destroying it, then
release the query. On Android 6 check for a redirect to the private kiosk task.
On Android 9 check for a call to start Lock Task. Neither action should occur
after stop. Repeat while remaining in the kiosk and verify a single lock action.

### Home after a local edit or import

On Android 9 or later, start with Home enabled in both settings and Android's
Lock Task flags. Disable Lock on Launch. Wait for owner setup to finish.

1. Turn Home off in the app. Pause and resume the same activity without
   stopping it. Hold the unchanged settings read and tap Lock. Check the Home
   flag when Lock Task starts and after the read finishes. Home must be off.
2. Restore the initial state. Repeat the pause and resume, then import settings
   that turn Home off while the read is pending. Verify the saved setting and
   Android's flags agree after the read finishes without restarting the app.
3. Repeat both cases with the read finished before the action. Verify the same
   outcome. Keep the main looper responsive while the worker is waiting.

### Manual Unlock across a return to the kiosk

With Lock on Launch off, use a test kiosk configured for manual Unlock without
a prompt. Lock the kiosk, tap Unlock and hold the device owner lookup. Stop
and resume the same activity before releasing the lookup. Check that the
earlier tap cannot unlock the resumed kiosk. Repeat while staying on screen
and verify the tap still works once. Also check that it expires if the
activity stays stopped.

### Leaving the kiosk during a local app launch

In Lock Task on Android 9 or later, enable the Home feature and allowlist a
second app. Hold the owner query after selecting that app in the launcher.
Pause and stop the kiosk activity without destroying it or starting a second
kiosk activity. Release the query. Verify that the stopped host sends no
launch intent and starts no Lock Task service. Repeat without leaving the
kiosk and verify that the selected app launches once.

### Kiosk actions during an unchanged settings refresh

On Android 9 and 13, use a device owner with Lock on Launch off and the
Lock Task Home feature on. Allowlist the kiosk and a second launchable app.
Wait for the WebView and owner setup. Run each case once without a refresh.
Restore the starting state before testing the overlap.

1. In `MainActivityWebViewRefreshTest`, hold the action's first
   `DevicePolicyManager.getLockTaskPackages` call on the policy worker.
2. Deliver `ACTION_APPLICATION_RESTRICTIONS_CHANGED` without changing any
   values. Hold the read with `BlockingRestrictionsShadow.onRead`. For remote
   commands, also try starting the read by pausing and resuming the same
   activity without stopping it.
3. Once the read starts, release the policy call. Let the worker return and
   drain the main looper before releasing the unchanged settings. Keep the
   UI responsive and finish both reads before the timeout.
4. Check the actual result once settings are current. A command completion
   event alone does not prove the action ran.

- Tap Lock, then test `lock` separately over MQTT and UnifiedPush. Each
  attempt should enter Lock Task once without a second tap or command.
- Start locked. Test local Unlock both without a prompt and after successful
  custom authentication. Test `unlock` over each transport. Each attempt
  should exit Lock Task once.
- With the device awake and unlocked, send `lock_device` over each transport.
  Verify one `lockNow()` call. On a device, verify Android itself locks.
- In Lock Task, select the second app locally, then exercise `launch_package`
  over each transport. Verify one launch intent for the intended component.

Repeat with the remote source disabled by the refresh or the local activity
stopped while waiting. Confirm the pending action cannot run later.

### Lock Task package edits during an unchanged refresh

Test adding and removing a package with the same owner and an authorised
settings session. Keep an unrelated entry on the list. For each edit, run
an uninterrupted control and repeat the unchanged refresh at two points.

1. Hold the package read used to compute the new list, after the capability
   check and before the write.
2. Separately, let Android apply `setLockTaskPackages` and hold the return
   from that call before the app verifies the result.

In each run, release the policy call before the settings read. Check that
`changeLockTaskPackage` reports success, the open list matches Android
without reopening the dialog and the unrelated entry survives. Count writes
to make sure an edit already applied by Android is not repeated.

### Saving Lock Task features and confirming owner changes

Use Android 9 and 13 with an authorised settings session. Record ownership
calls in a Robolectric device policy shadow so each case starts with the
same owner. Run each action once without a refresh, then repeat it with
the following timing.

1. Tap Save or confirm the owner action. Pause the first
   `getLockTaskPackages` call made by `getCapabilities` for that action.
2. Send `ACTION_APPLICATION_RESTRICTIONS_CHANGED` with unchanged managed
   settings. Wait for `BlockingRestrictionsShadow.onRead` to start.
3. Release the capability query. Keep the settings read pending until a
   second task can acquire the policy worker and the main looper has run.
   Verify the UI stays responsive and no write has occurred.
4. Return the unchanged settings before the timeout. Check the result
   without tapping Save or confirming a second time.

In `ManagementSettingsUiTest`, open each feature separately, change its value
and check that the dialog closes and the saved value survives reopening.
Cover Home, Overview, Global Actions, Notifications, System Info and Keyguard.
Enable Home before testing Overview and Notifications. Include Block Activity
Start in Task on Android 11 and later.

In `DeviceOwnerWorkerTest`, exercise native device owner removal, full-user
profile owner removal and transfer to a selected admin separately. Expect
one call to the corresponding Android method with the original target.
Verify the result reported to the caller as well as the call count.

Repeat with the settings session replaced or the action cancelled during
the read. No delayed write should occur. If Android has already received
the write, a later refresh must never cause a second one.

### MQTT disablement

1. Connect the foreground service to the loopback broker in
   `MqttServiceConnectionTest`. Verify that an ordinary settings message can
   change the home URL. Record that URL and leave it unmanaged.
2. Change `mqtt.enabled` to `false`, deliver the restrictions broadcast and
   hold the read. While the worker is waiting, publish this message to the
   fixture's `test/settings` topic.

   ```json
   {
     "messageId": "during-refresh",
     "showToast": false,
     "reloadActivity": false,
     "data": {
       "settings": {
         "web_content.home_url": "https://example.com/during-refresh"
       }
     }
   }
   ```

3. Release the read and wait for the client to disconnect. Check the saved home
   URL both immediately and after reopening the app. It must retain the value
   recorded in step 1. Checking only for a disconnect misses a settings write
   that completed while the read was pending.
4. Also test the interval before broadcast delivery. Set the Android restrictions
   to disable MQTT, leave the broadcast queued and invoke
   `MqttManager.dispatchSubscriptionIfActive` with the connected client. Verify
   that the handler never runs for the disabled connection.
5. Repeat with an unchanged policy and verify that normal message processing
   continues after the refresh.

Check outbound events separately. With an established connection, hold the
managed disable read and call `publishUrlChangedEvent` with a unique test URL.
Inspect the loopback broker's `test/events` messages during the read and after
disconnect. The URL must never arrive. Verify that the same event reaches the
broker when MQTT stays enabled.

### MQTT before notification and during a service restart

Use the loopback broker in `MqttServiceConnectionTest` and test data only.

1. Connect, change Android's MQTT setting to disabled and leave the change
   broadcast queued. Publish a unique test URL during this interval. After the
   refresh and disconnect, verify that the broker never received the URL.
2. With the previous enabled settings cached and the client disconnected, start
   the foreground service before the disable broadcast. Repeat while the disable
   read is in progress. Check that the broker receives no connection, subscriptions
   or status message. Check the broker separately from the service notification.
3. Start disconnected and change the managed port to a second test broker. Hold
   the refresh across service startup. Once the new port is effective, publish a
   test event. Only the second broker should see a connection and the event.

### MQTT when returning without a foreground service

Use the loopback broker with Home Assistant off. Verify the connection and all
three subscriptions on the first return to the kiosk in each case.

1. Let the app observe managed MQTT disablement, then stop the activity.
   Enable MQTT before the activity returns, holding the new read across
   start and resume. Release the read. Repeat with the change already loaded
   at start and with foreground service mode enabled.
2. Keep MQTT enabled. Hold an unchanged read past the five-second connection
   check, then release it with the activity still visible. Verify that the
   app connects without a second stop and start. A stopped activity with no
   service must stay disconnected.

### Accepted MQTT messages during an unchanged refresh

Start with two history entries. Use separate message IDs for a clear-history
command, a home URL change without activity reload and a settings request.
Wait for acceptance on all three subscriptions before the main looper runs
the handlers. Start a managed refresh, drain the looper while the read is
pending, then release it with identical settings.

Check for exactly one history entry, the updated home URL and one reply with
the original request ID. Send a follow-up request to verify the connection
still works. Repeat without a refresh and compare outcomes. In a separate
run, disable MQTT during the refresh and verify the pending work is dropped.

### MQTT replies during activity recreation

Use `MqttActivityHandoffTest` on Android 9 and 13 with foreground service
mode off. Repeat the following sequence on one connection with unique
request IDs for every cycle.

1. Wait for subscriptions, then destroy the activity for a configuration
   change. Confirm the original broker connection stays open.
2. Send `get_settings` and wait for its ID on `requestsFlow` before creating
   the replacement activity. Let the replacement resume with unchanged
   settings, then send a second request.
3. Check the broker's `requestMessageId` values. Both replies must arrive
   once, in order, without reconnecting or resubscribing. Record missing
   replies separately from late or duplicate replies.

For a controlled overlap, start the resume refresh after the handler checks
the session but before the final publish check. Let the unchanged read finish
and verify the first reply still arrives. Repeat with the session replaced.
The new connection must never receive the old request's reply.

### MQTT while Android holds the foreground service start

Use `MqttActivityHandoffTest` on Android 9 and 13. Enable foreground service
mode and automatic reconnect. Keep the original start intent queued until
the indicated step. Run each case with a fresh connection.

1. Disconnect manually and wait for shutdown. Tap Connect, hold the broker's
   CONNACK and stop the last activity. Acknowledge the connection and let
   that socket close. Deliver the queued start. Verify that a new connection
   answers a settings request without reopening the app. Repeat with an
   explicit cancellation of the second attempt. This time the service must
   stay disconnected.
2. Tap Restart, stop the activity and let the broker acknowledge the
   disconnect event before Android delivers the queued start. Deliver it,
   accept the new connection and request settings. Verify a single success
   callback, no cancellation notice and one reply.
3. Deliver the start and confirm the service answers requests after the last
   activity is destroyed. Make foreground promotion fail on a repeated start.
   Verify that the service releases the wake lock and closes the unowned
   socket. Reopen the app and verify one reply to a new request. Repeat with
   a started activity present and verify it keeps the existing connection.

### Remote commands during an unchanged settings read

Exercise the following cases on Android 9 and 13. First let the read finish
before continuing the command, then repeat with the read pending. Keep the
main looper responsive. Verify the resulting page, launch intent or broker
reply even when the command reports completion.

1. With two history entries in `MainActivityWebViewRefreshTest`, send
   `go_back` from the second page. Pause the history worker after it queues
   the selection. Pause and resume the same activity and hold the managed
   settings read. Run the history lookup, then release the unchanged read.
   Check that the same WebView loads the first URL and the cursor moves once.
   Repeat with `go_forward` from the first page. Run both directions over
   MQTT and UnifiedPush.
2. Send a UnifiedPush `launch_package` command for a test app while the
   kiosk is visible. Start an unchanged refresh during the lock mode lookup
   and release it after the lookup returns. Verify a single launch of the
   requested app. Separately, use a test build whose application ID differs
   from its activity's package. Supply the fully qualified launcher class
   reported by Android and check the exact component in the launch intent.
3. Set the user agent to `test-${DEFAULT_USER_AGENT}`. Send `get_settings`
   over MQTT with `evaluateVariables` enabled for `web_engine.user_agent`.
   Hold variable resolution while resuming the activity. Finish resolution
   before releasing the unchanged settings read. Send a second request with
   a different ID. Verify both replies arrive once on the original connection
   and the first contains the expanded user agent.

Repeat with the source disabled during the read. Pending commands must not
execute after disablement. A replacement broker connection must never receive
a reply belonging to the earlier session.

### WebView startup with MQTT templates

Hold WebView warm-up in a fresh process. With MQTT enabled and Home Assistant
off, compare a literal Will payload with `${DEFAULT_USER_AGENT}`. Record calls
to `WebSettings.getDefaultUserAgent` during activity creation. Check that the
lifecycle thread does not initiate provider work while startup is pending.

### UnifiedPush delivery and registration

Use a matching registration instance and encrypted test messages. Start each
case with the original policy loaded and verify the corresponding operation
works before changing policy.

1. Disable `unifiedpush.enabled` in Android. Before delivering the broadcast,
   send a settings message changing an unmanaged home URL. Process the
   broadcast and verify that the original URL is still saved.
2. Queue a `clear_history` command with two entries in history. Start the
   disable refresh before dispatch and hold the read. Drain the command queue,
   release the read and verify that both entries remain.
3. Turn off `unifiedpush.store_endpoint_credentials` in Android. Deliver a new
   endpoint before the broadcast. Verify that the stored URL, public key and
   authentication secret are redacted both before and after the refresh.
4. Repeat step 2 with an unchanged configuration. Let the main looper process
   the queued command while the read is pending, then release the read and
   drain the queue. Verify one command completion and one remaining history
   entry. This checks that an ordinary resume still permits accepted work.

### Certificate decisions during a policy change

1. Set `web_engine.mutual_tls` to `example.com=managed-alias`. Verify that
   `onChoosePrivateKeyAlias` accepts this alias for the app UID and matching
   HTTPS site.
2. Remove the rule and hold the refresh after the broadcast. Repeat the
   callback while the read is pending and after it completes. Neither call
   should return the old alias.
3. On a test device, also check a new WebView connection and a PDF request
   during a change from `PROCEED` to `BLOCK` in `web_engine.ssl_error_mode`.
   Use a test server with an invalid certificate and verify that neither
   request proceeds under the previous policy.
4. With `PROMPT` selected, open a certificate warning on a test site. Expand
   Advanced, pause and resume the activity, then choose Proceed during the
   refresh. Return the same policy and check that the active request completes
   once. Repeat with `BLOCK` and verify that the request is cancelled.
5. With `PROMPT` selected, hold an unchanged refresh before the built-in PDF
   viewer first needs a certificate warning. Release the read and check that
   the current PDF shows one warning. Compare with a load after the refresh.
   Cancel the warning in both runs. Replacing the PDF while waiting must
   discard the old request.

### Cold launch and state restoration

1. Hold the first managed settings read. Open a test link with `ACTION_VIEW`,
   then tap the launcher icon before releasing the read. The kiosk should open
   the link once. Repeat with a second valid link in place of the launcher
   intent and verify that the newer link wins.
2. On Android 14, enter a search term on the settings screen, save activity
   state and recreate the process. Use a slow initial settings read so that
   the loading screen appears before the main content. Compare the restored
   screen and search term with an immediate read. Keep the same authentication
   requirements in both runs and check that the Assist guard remains in place.

### Initial owner lookup failure

With Lock on Launch enabled, make `BlockingOwnerShadow.onQuery` fail before
activity creation. Check whether the kiosk provides a recovery path while the
owner service is unavailable. Restore the service and verify that the pending
launch locks once. Repeat with failure starting after owner preparation to
exercise the separate retry limit for the lock operation.

## Shizuku activation

`OwnerActivationTest` covers explicit user targeting, both ownership commands,
nonzero designated full-user IDs, rejection of secondary/work-profile targets,
unknown designated full-user responses, pre-Android-14 full-system-user
detection, and setup restoration on success, command failure, and exceptions.
Client tests cover permission and service lifecycle failures. UI tests cover
role selection and result display. `ShizukuActivationTest` exercises activation
on Android 12 with a fake transport, plus Android 6 and 11 compatibility cases.
`OwnerActivationTest` verifies that Android 6–11 use normal ownership commands
without setup-state reads or writes, and Android 5 rejects activation before
running commands. Error tests cover collapsed stacktraces and their original
exception causes. These tests do not provision a device or emulate the Shizuku
server.

On disposable devices, test both owner choices with Shizuku running as ADB/shell
and root. Record the original and final setup state, the result dialog, and
`dumpsys device_policy`. Include Android 6–11, Android 12+, and Android 14+ with a
nonzero designated full user where available. Test Profile Owner activation
from a managed work profile and a secondary full user, and confirm Device Owner
activation is blocked there before changing setup state.

On Android 12+ with full user ID 0, deactivate the existing owner, create
and start a work profile, then reactivate Device Owner. Keep existing accounts
and their apps enabled. Test the standard ADB command first, then Shizuku and
the documented ADB method for retaining accounts and work profiles separately.
Clear ownership between attempts. Confirm accounts are still present, apps
remain enabled, the work profile is retained and Lock Task policies work.
Check the owner role and confirm a work-profile copy does not become Device
Owner. Record any OEM-specific failures.

Test existing accounts, conflicting ownership, denied permission, disconnects,
and navigation during activation. Confirm setup restoration after failed
commands on Android 12+, and no setup-state changes on Android 6–11. Before
Android 6, verify that the provider is disabled and the activation action is
absent.

`DhizukuVersionCompatibilityTest` covers shared ownership, permission callbacks,
native-owner priority and reconnects during Lock Task startup on SDKs 21, 22,
23, 24 and 28. `DhizukuBridgeTest`
exercises the packaged clients on SDKs 21–24 with a simulated provider and
Binder server. It checks the client version, permission intent and result,
policy forwarding and Lock Task listener support.

Install the same optimised APK on each Android version in the
[Dhizuku setup table](../content/docs/activation/dhizuku.mdx). Test both
permission on launch and the manual request. Confirm polling on SDKs 21–22
and listener registration on SDK 23+ with a server that supports it.
Check that server restarts and permission revocation leave polling active.
With permission granted and the kiosk off the allowlist, restart Dhizuku while
a lock request is waiting for the service. Verify that the kiosk is allowlisted
before Lock Task starts. If the service keeps reconnecting, confirm that the
attempt ends without a pinning prompt and that locking works after recovery.

The real-device Shizuku matrix must not be reported as passed without running it.

For authentication regression checks, test both the personal and work copies
with unified and separate work-profile screen locks. A successful biometric or
PIN/pattern/password prompt must open settings without a Keystore operation.
Cancel, lock out, replace the activity, or lock the kiosk while a prompt is open.
Late callbacks must not authenticate a newer request or revive an expired
session. Also verify custom passwords and Android 5 credential fallback.
