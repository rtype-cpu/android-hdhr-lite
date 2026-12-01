"""Makes the key that release builds are signed with. Run once.

    python tools/make_release_key.py

It writes release-key/release.jks and release-key/keystore.properties (a random password, never shown).
Neither is kept in the repository. KEEP A COPY OF THAT FOLDER SOMEWHERE SAFE: Android only accepts an
update of an installed app if it is signed with the same key, so losing it means every later version has
to be installed afresh.

Needs keytool, which comes with the Java development kit.
"""
import os
import secrets
import subprocess
import sys

here = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "release-key")
store = os.path.join(here, "release.jks")
if os.path.exists(store):
    sys.exit("release-key/release.jks is already there: it is not made again")
os.makedirs(here, exist_ok=True)
password = secrets.token_urlsafe(24)
subprocess.run(["keytool", "-genkeypair", "-keystore", store, "-storetype", "PKCS12", "-alias", "release", "-keyalg", "RSA", "-keysize", "4096",
                "-validity", "18250", "-dname", "CN=android-hdhr-lite", "-storepass:env", "KEYPASS"],
               env=dict(os.environ, KEYPASS=password), check=True)
with open(os.path.join(here, "keystore.properties"), "w", encoding="utf-8") as f:
    f.write("storeFile=../release-key/release.jks\nstorePassword=%s\nkeyAlias=release\nkeyPassword=%s\n" % (password, password))
print("made release-key/release.jks; keep a copy of the release-key folder somewhere safe")
