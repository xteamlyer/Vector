#!/system/bin/sh
MODDIR="${0%/*}"
cd "$MODDIR" || exit 1
apk="$PWD/daemon.apk"
if [ "@DEBUG@" = true ] && [ -r /data/local/tmp/daemon.apk ]; then
    apk=/data/local/tmp/daemon.apk
fi
if ! /system/bin/app_process -Djava.class.path="$apk" -Xnoimage-dex2oat \
    /system/bin --nice-name=VectorCli org.matrix.vector.daemon.Cli stop --emulated-soft-reboot; then
    log -p w -t Vector "Soft reboot: daemon unavailable or cleanup incomplete"
fi
exit 0
