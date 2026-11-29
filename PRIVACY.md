# Privacy

MyRec processes video, images, sound, and captions on the phone. It has no
advertising or analytics SDK and does not upload media for inference.

Projects and preferences live in Android app storage. Downloaded models use the
app's external-files directory; processing files use its cache. Exports go to
the Android media library under `Movies/MyRec`.

Camera and microphone permissions are used for recording. Bluetooth access
supports accessory routing. Import uses the system picker. Sharing sends the
chosen export to the app you select.

Optional Remote editing opens an encrypted connection on the local network.
The computer you approve can read timeline content and rendered media, edit
the open project, and work with copies made during the session. Disconnect
in the editor or leave the app to close the connection.

Optional model downloads contact Hugging Face, GitHub, and their delivery
providers. Those services receive ordinary request information, including an
IP address. Model requests contain no recordings or transcripts. Development
tools also contact runtime source hosts and Maven.

Uninstalling MyRec removes its private projects, models, and cache. Exported
movies remain in the media library. Removing an edit does not delete the
original imported media.

MyRec uses `org.myrec.app`. The earlier `org.yourec.app` installation has separate
storage; MyRec does not automatically read, move, or remove it.
