# The phones link over a fixed Wi-Fi Direct group whose credentials the NFC tap hands over

The two phones need a fast, local, no-router link for live video and clip copies, and pairing must be zero-button. We use a Wi-Fi Direct group with a fixed network name and password created for the Pair; the NFC tap that makes the Pair carries those credentials (later taps between the same phones never resend them) (and each phone's key fingerprint, see ADR 0002), so joining needs no system pop-up and no discovery. Wi-Fi Direct's normal "pick a peer" flow was rejected because it shows a "Connect?" system pop-up on the camera phone and lists nearby devices. The phones stay on their normal Wi-Fi at the same time.

Verified by the prototype (branch `prototype/remote-camera-control`) on a Pixel 7 and a Pixel 11 Pro.
