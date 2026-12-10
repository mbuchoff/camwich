# The phone that was the camera when the pair was made hosts the Wi-Fi Direct group forever

A Swap exchanges roles but does not move the Wi-Fi Direct group: the phone that was the camera at pairing time keeps hosting it and runs the TLS server at `192.168.49.1:8765`; the other phone always joins. This keeps Swap instant (moving the group would drop the link for ~5 s) at the cost of running a foreground service on both phones during a session, because a host or joiner in Doze cannot keep the link (confirmed on the prototype). Transport roles (host/joiner, server/client) are therefore independent of app roles (Camera phone/Remote), and role agreement after a dropped link is settled by the Hello message, not by the network.

Considered: the camera phone always hosts and Swap moves the group (rejected by the user in favour of an instant Swap).
