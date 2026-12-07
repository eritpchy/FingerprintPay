SKIPUNZIP=1
[ "$API" -ge 23 ] || abort '! Android 6.0+ required'
case "$ARCH" in arm) ABI=armeabi-v7a; ABI32=armeabi-v7a;; arm64) ABI=arm64-v8a; ABI32=armeabi-v7a;; x86) ABI=x86; ABI32=x86;; x64) ABI=x86_64; ABI32=x86;; *) abort '! Unsupported architecture';; esac
unzip -o "$ZIPFILE" 'verify.sh' -d "$TMPDIR" >&2
[ -f "$TMPDIR/verify.sh" ] || abort '! Missing integrity verifier'
. "$TMPDIR/verify.sh"
for name in module.prop description.original worker.jar payload-manifest.json service.sh runtime-status.sh update.sh uninstall.sh sepolicy.rule; do extract "$ZIPFILE" "$name" "$MODPATH"; done
mkdir -p "$MODPATH/bin" "$MODPATH/webroot"
extract "$ZIPFILE" "bin/$ABI/fpconfig" "$MODPATH/bin" true
set_perm "$MODPATH/bin/fpconfig" 0 0 0755
extract_webui() {
  local name="$1" destination="$2"
  unzip -oj "$MODPATH/worker.jar" "assets/$name" -d "$destination" >&2 || abort_verify "Cannot extract WebUI $name"
  verify_file "$ZIPFILE" "webroot/$name" "$destination/$(basename "$name")"
}
extract_webui manifest.json "$MODPATH/webroot"
"$MODPATH/bin/fpconfig" webui-files "$MODPATH/webroot/manifest.json" > "$TMPDIR/webui-files" || abort '! Invalid WebUI manifest'
while IFS= read -r name; do
  destination="$MODPATH/webroot/$(dirname "$name")"
  mkdir -p "$destination"
  extract_webui "$name" "$destination"
done < "$TMPDIR/webui-files"
mkdir -p "$MODPATH/zygisk"
extract "$ZIPFILE" payload.bin "$TMPDIR"
install_library() {
  local abi="$1" name="lib$MODULE_LIB_NAME.so" parts="$TMPDIR/library-$1"
  mkdir -p "$parts" || abort '! Cannot prepare native library'
  extract "$ZIPFILE" "lib/$abi/$name.head" "$parts" true
  extract "$ZIPFILE" "lib/$abi/$name.tail" "$parts" true
  cat "$parts/$name.head" "$TMPDIR/payload.bin" "$parts/$name.tail" > "$MODPATH/zygisk/$abi.so" || abort '! Cannot restore native library'
  verify_file "$ZIPFILE" "lib/$abi/$name" "$MODPATH/zygisk/$abi.so"
}
install_library "$ABI32"
if [ "$ABI" != "$ABI32" ]; then
  install_library "$ABI"
fi
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/bin/fpconfig" 0 0 0755
DATA=/data/adb/fingerprintpay
mkdir -p "$DATA/bin" || abort '! Cannot create configuration directory'
chmod 0700 "$DATA" "$DATA/bin" || abort '! Cannot protect configuration directory'
ui_print '- 使用独立配置和凭据，旧数据保留供回滚'
ui_print '- 请在模块设置页选择应用并重新录入密码'
# All extraction and integrity checks have completed before retiring predecessors.
for base in /data/adb/modules /data/adb/modules_update; do
  for framework in zygisk riru; do
    for app in wechat alipay taobao qq unionpay all; do
      [ "$framework-module-xfingerprint-pay-$app" = "$MODULE_LIB_NAME" ] && continue
      old="$base/$framework-module-xfingerprint-pay-$app"
      if [ -d "$old" ] && [ ! -L "$old" ]; then
        touch "$old/disable"
        ui_print "- 已停用旧模块并保留回滚数据：$framework / $app"
      fi
    done
  done
  for id in xfingerprint-pay-batch-installer zygisk-biometric-pay; do
    old="$base/$id"
    if [ -d "$old" ] && [ ! -L "$old" ]; then touch "$old/disable"; fi
  done
done
sh "$MODPATH/runtime-status.sh" publish-installation || :
if [ "$(sh "$MODPATH/runtime-status.sh" xposed-installation)" = installed ]; then
  ui_print '- 检测到 Xposed 版指纹支付。保留 Zygisk 版时，请先在系统应用设置中卸载 Xposed 版 APK。'
fi
ui_print '- 安装完成，重启后启用。请在模块 WebUI 录入密码。'
