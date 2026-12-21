Kiosk:
    Backups don't seem to be working

    Switch to Stock should be removed if "Disable Stock Tonal" is "Disabled" (this button needs to be renamed, something other than enable/disabled or on/off)

    On first cloud sync we should always push local data first. on subsequent syncs cloud can win.  We don't want to loose actual user profiles to dummy data.  Or never sync `111111-111` and `2222-222` test user ids

    Exercise Catalog should be it's own App Settings Page/Button.  Each button here should not show it's HRA value, and should be at least 2 wide, probably3 since we have 146 current exercises.

    Hardware & Diagnostics
        Remove Publish Home Assistant Test Event
        Remove Check for App Updates
        Move Export -> Move to Application Settings > Admin
        Remove Send Bug Report
        Remove Application Settings Button
        Remove Standalne & Sync button

    How does the user recover after a motor fault?

    App Settings 
        Rename Network and TLS to just Network
        Each Button should have an icon

    See @Debug Logs/swonal-bug-report-v2.29.0.txt

    The Expirimental Lifting modes cause the UI to jump becuase their friendly string under the weight circle are too long.
    ^^^ Needs cleaner user facing strings under the weight wheel.

Companion:
    Sticky footer, buttons too tall
    Builder Page needs mobile readability pass

Mobile:
  Drop the Kiosk, and API since the auto discover is working.

  I clicked push to send it to my watch and it says sending to Pixel Watch 5, (3%) then nothing.
  Dierct push failed: Channel closed before stream finished

  Seems like everytime the tonal starts the weights are engaged.

  PRs of 0 reps should not be saved, nor 0 LB/KG

  The android App user switch doesn't seem to share the main app user profile colors

  Where's the swocial?

  Icon should have transparent background - not white

Wear:

Server:
    How do we sync the Catalog and Media from Server to Kiosk.
    Kiosk Media doesn't make sense, no one is going to configure it there
    Server Settings Should map 1:1 to Application Settings
    Don't seed server with dummy data at all

Questions:
    Can we persist superuser across boot? versions?

Bugs:
    Installed update but still can't run new expirimental profiles. - 2.29
    No way to restore from backup / exports

Feature Ideas
    Missing Tonal Features ?
        Smart View Form - Use the camera to watch/correct posture/form - feature request issue only for now
        Tonal has "3 Step" QR Code process to sync data to Googler Health / Apple Health
        Other missing features
        Tonal has pilates straps.  Lets add that mode too, it's an optional accessory
    Import from tonal
        https://github.com/curlrequests/toneget

