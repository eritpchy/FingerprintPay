#!/system/bin/sh
MODDIR=${0%/*}
sh "$MODDIR/runtime-status.sh" watch >/dev/null 2>&1 &
if ! runcon -- u:r:fingerprintpay_config:s0 /system/bin/true 2>/dev/null; then
  magiskpolicy --live --apply "$MODDIR/sepolicy.rule" || exit 1
fi
DATA=/data/adb/fingerprintpay
mkdir -p "$DATA/bin"
chmod 0700 "$DATA" "$DATA/bin"
cp "$MODDIR/bin/fpconfig" "$DATA/bin/fpconfig.new"
chmod 0700 "$DATA/bin/fpconfig.new"
mv -f "$DATA/bin/fpconfig.new" "$DATA/bin/fpconfig"
mkdir -p /data/misc/fingerprintpay
chmod 0711 /data/misc/fingerprintpay
cp "$MODDIR/worker.jar" /data/misc/fingerprintpay/worker.jar.new
chown 0:0 /data/misc/fingerprintpay/worker.jar.new
chmod 0444 /data/misc/fingerprintpay/worker.jar.new
chcon u:object_r:fingerprintpay_resource_file:s0 /data/misc/fingerprintpay/worker.jar.new
mv -f /data/misc/fingerprintpay/worker.jar.new /data/misc/fingerprintpay/worker.jar
chmod 0444 "$MODDIR/worker.jar"
chcon u:object_r:fingerprintpay_resource_file:s0 "$MODDIR/worker.jar" "$MODDIR/resources.apk"
runcon -- u:r:fingerprintpay_config:s0 /system/bin/sh -c 'exec "$1" serve' sh "$DATA/bin/fpconfig" &
