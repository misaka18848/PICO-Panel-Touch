param([string]$SetId, [double]$X = 0.15, [double]$Y = 0.05, [double]$Z = -0.75,
      [double]$YawDeg = 25, [double]$W = 0.30, [double]$H = 0.159,
      [string]$Device = "<device-ip>:5555")

# Helper: dump the panel list from the payload and optionally pose one panel.
$dev = $Device
adb connect $dev | Out-Null
adb -s $dev shell "input keyevent 224" | Out-Null

if (-not $SetId) {
    adb -s $dev shell "am start -n com.picoxr.overlaytest/.MainActivity" | Out-Null
    Start-Sleep -Seconds 2
    adb -s $dev shell "am broadcast -n com.picoxr.overlaytest/.OverlayReceiver -a com.picoxr.overlaytest.SHOW --es mode app" | Out-Null
    Start-Sleep -Seconds 3
    adb -s $dev shell "su -c 'cat /data/user/0/com.picoxr.xrshell/files/pt_debug.txt'" 
    return
}

$half = $YawDeg * [Math]::PI / 360.0
$qy = [Math]::Sin($half)
$qw = [Math]::Cos($half)
$cmd = "set $SetId $X $Y $Z 0 $qy 0 $qw $W $H"
adb -s $dev shell "su -c '/data/adb/modules/panel_touch/bin/ptctl $cmd'"
Start-Sleep -Seconds 2
adb -s $dev shell "su -c 'cat /data/user/0/com.picoxr.xrshell/files/pt_debug.txt'" | Select-Object -First 4
adb -s $dev shell "screencap -p /sdcard/pt_test.png" | Out-Null
$tmp = Join-Path $env:TEMP "pt_test.png"
adb -s $dev pull /sdcard/pt_test.png $tmp | Out-Null
Write-Host "screenshot: $tmp"
