# A tap is the trust: each phone's key is exchanged by NFC and pinned for a TLS 1.3 link

Pairing stays zero-button, so whoever touches a phone while it shows the pairing prompt can pair with it; the user accepted that ("The odds are very low that a malicious user will be running this app and be only a few inches away."). What we do protect is the link: each phone generates its own key pair at install, the tap swaps SHA-256 fingerprints of the public keys, and all phone-to-phone traffic is TLS 1.3 with mutual authentication pinned to those fingerprints. Someone who learns the Wi-Fi Direct password can join the network but cannot talk to the app.

Considered: a 4-digit confirmation code on first pairing (rejected as friction for a near-zero risk), and the prototype's shared session key in the clear (rejected: anyone with the password could watch and control).
