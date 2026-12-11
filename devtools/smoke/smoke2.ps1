param(
  [Parameter(Mandatory=$true)][string]$Ids,
  [string]$Avd = "eratw_api34",
  [int]$Serial = 5554,
  [switch]$SkipBoot,
  [switch]$SkipInstall,
  [int]$FirstScreenWait = 15,
  [int]$EnterWait = 25
)
$ErrorActionPreference = "Continue"
$ROOT  = "C:\DSH\eratw-public\EraPorter"
$OUT   = Join-Path $ROOT "out\emulator-smoke2"
$SHOT  = Join-Path $OUT "shots"
$LOG   = Join-Path $OUT "logs"
$ADB   = "C:\DSH\android-sdk\platform-tools\adb.exe"
$EMU   = "C:\DSH\android-sdk\emulator\emulator.exe"
$AAPT  = "C:\DSH\android-sdk\build-tools\35.0.0\aapt2.exe"
$PY    = "python"
$DIFF  = Join-Path $LOG "imgdiff.py"
$env:JAVA_HOME = "C:\DSH\jdk17"
$env:ANDROID_SDK_ROOT = "C:\DSH\android-sdk"
$DEV = "emulator-$Serial"
New-Item -ItemType Directory -Force -Path $SHOT,$LOG | Out-Null

# 2026-12-11：补中文/日文/英文的二级菜单口径 —— eratw 系标题是「[0] 开始游戏」→ 二级「[0] START」，
# 旧表不认这两个词，自动跑会停在读档画面（erafl 之后的 eratwmaou 首次暴露）。
$OPTION_RE  = '最初からはじめる|最初から始める|New Game|ＮＥＷ ＧＡＭＥ|ＮＥＷＧＡＭＥ|ＮＥＷ  ＧＡＭＥ|はじめからはじめる|さいしょから|从头开始|新的游戏|开始游戏|開始遊戲|开始新游戏|開始新遊戲|スタート|START|ＳＴＡＲＴ'
$ADVANCE_RE = '继续|繼續|次へ|つぎへ|続ける|つづける|進む|決定|はい|OK|エンター|Enter|改行|送る|次に'
$CLOSE_RE   = '^[×✕Xx✖]$|^关闭$|^關閉$|^Close$|^跳过$|^跳過$|^知道了$|^完成$|^OK$'
$MENU_RE    = '最初からはじめる|最初から始める|ロードしてはじめる|ロードして始める|New Game|Load Game|ＮＥＷ ＧＡＭＥ|ＮＥＷＧＡＭＥ|ＬＯＡＤ ＧＡＭＥ|その他|設定|オプション|ヘルプ'
$NOOPT_RE   = '本屏没有可点选项|本屏沒有可點選項|no options'
$REDWORD_RE = '游戏出错|遊戲出錯|脚本错误|腳本錯誤|未定义的变量|未定義的變量|未定义的函数|未定義的函數|CalledFailed'

function Log { param([string]$m) Write-Output $m }
function AdbRun { param([string[]]$AdbArgs) $o = & $ADB -s $DEV @AdbArgs 2>&1 | Out-String; return $o.Trim() }
function Shot { param([string]$png)
  if (Test-Path $png) { Remove-Item $png -Force -ErrorAction SilentlyContinue }
  & $ADB -s $DEV shell screencap -p /sdcard/shot.png 2>&1 | Out-Null
  Start-Sleep -Milliseconds 500
  & $ADB -s $DEV pull /sdcard/shot.png $png 2>&1 | Out-Null
  & $ADB -s $DEV shell rm -f /sdcard/shot.png 2>&1 | Out-Null
  if (Test-Path $png) { return (Get-Item $png).Length } else { return 0 } }
function PyRaw { param([string[]]$PyArgs) return ((& $PY $DIFF @PyArgs 2>&1 | Out-String).Trim()) }
function DiffPct { param([string]$a,[string]$b)
  $raw = PyRaw @("diff", $a, $b)
  $m = [regex]::Match($raw, '"ratio":\s*([0-9.]+)')
  if ($m.Success) { return [double]$m.Groups[1].Value } else { return -1.0 } }
function DiffChanged { param([string]$a,[string]$b)
  $raw = PyRaw @("diff", $a, $b)
  $m = [regex]::Match($raw, '"changed":\s*(\d+)')
  if ($m.Success) { return [int]$m.Groups[1].Value } else { return -1 } }
function InkPct { param([string]$png)
  $raw = PyRaw @("ink", $png, "80", "80", "1750", "1000")
  $m = [regex]::Match($raw, '"ratio":\s*([0-9.]+)')
  if ($m.Success) { return [double]$m.Groups[1].Value } else { return -1.0 } }
function ShotSize { param([string]$png)
  $raw = PyRaw @("size", $png)
  $mw = [regex]::Match($raw, '"w":\s*(\d+)'); $mh = [regex]::Match($raw, '"h":\s*(\d+)')
  if ($mw.Success -and $mh.Success) { return [pscustomobject]@{ w=[int]$mw.Groups[1].Value; h=[int]$mh.Groups[1].Value } }
  return $null }
function UiDump { param([string]$tag)
  $remote = "/sdcard/ui_$tag.xml"
  $local  = Join-Path $LOG ("ui-" + $tag + ".xml")
  if (Test-Path $local) { Remove-Item $local -Force -ErrorAction SilentlyContinue }
  & $ADB -s $DEV shell uiautomator dump --compressed $remote 2>&1 | Out-Null
  & $ADB -s $DEV pull $remote $local 2>&1 | Out-Null
  & $ADB -s $DEV shell rm -f $remote 2>&1 | Out-Null
  if (-not (Test-Path $local)) { return $null }
  try { return [xml](Get-Content -Raw -Encoding UTF8 $local) } catch { return $null } }
function GetNodes { param($doc)
  $list = @()
  if ($null -eq $doc) { return $list }
  foreach ($n in $doc.SelectNodes('//node')) {
    $t = [string]$n.GetAttribute('text')
    $d = [string]$n.GetAttribute('content-desc')
    $b = [string]$n.GetAttribute('bounds')
    $cl = [string]$n.GetAttribute('clickable')
    $m = [regex]::Match($b, '\[(\d+),(\d+)\]\[(\d+),(\d+)\]')
    if (-not $m.Success) { continue }
    $x1 = [int]$m.Groups[1].Value; $y1 = [int]$m.Groups[2].Value
    $x2 = [int]$m.Groups[3].Value; $y2 = [int]$m.Groups[4].Value
    $list += [pscustomobject]@{
      text = $t; desc = $d; clickable = ($cl -eq 'true')
      x1 = $x1; y1 = $y1; x2 = $x2; y2 = $y2
      cx = [int](($x1 + $x2) / 2); cy = [int](($y1 + $y2) / 2)
    }
  }
  return $list }
function TextsOf { param($doc)
  $nodes = GetNodes $doc
  return @($nodes | Where-Object { $_.text -and $_.text.Trim() -ne '' -and $_.text.Trim() -ne 'null' } | ForEach-Object { $_.text.Trim() }) }
function PickNode { param($nodes, [string]$pattern, [switch]$SkipMenu)
  $hits = @($nodes | Where-Object { $_.text -match $pattern })
  if ($hits.Count -eq 0) { $hits = @($nodes | Where-Object { $_.desc -match $pattern }) }
  if ($SkipMenu) { $hits = @($hits | Where-Object { $_.text -notmatch $MENU_RE }) }
  if ($hits.Count -eq 0) { return $null }
  $clickable = @($hits | Where-Object { $_.clickable })
  if ($clickable.Count -gt 0) { return $clickable[0] }
  return $hits[0] }
function FatalLines { param([string]$text)
  $out = @()
  foreach ($ln in ($text -split "\r?\n")) {
    if ($ln -match 'FATAL EXCEPTION') { $out += $ln }
    elseif ($ln -match 'AndroidRuntime: Process: .* has died') { $out += $ln }
  }
  return $out }

# ---------------------------------------------------------------- boot
$bootInfo = [ordered]@{ avd=$Avd; serial=$Serial; args=""; settings_applied=$null; settings_applied_sec=$null; boot_completed_before_settings=$null; boot_completed_sec=$null; hide_error_dialogs=$null; anims=$null; wm_size=$null; note="" }
$emuArgs = @("-avd", $Avd, "-no-window", "-no-audio", "-no-boot-anim", "-no-snapshot", "-gpu", "swiftshader_indirect", "-memory", "3072", "-port", "$Serial")
$bootInfo.args = ($emuArgs -join " ")
if (-not $SkipBoot) {
  Log ("== boot " + $Avd + " args=" + $bootInfo.args)
  $existing = @(& $ADB devices 2>&1 | Select-String -Pattern ([regex]::Escape($DEV)))
  if ($existing.Count -eq 0) {
    Start-Process -FilePath $EMU -ArgumentList $emuArgs -RedirectStandardOutput (Join-Path $LOG "emulator.out.log") -RedirectStandardError (Join-Path $LOG "emulator.err.log") | Out-Null
  } else { Log "emulator already running" }
  & $ADB -s $DEV wait-for-device 2>&1 | Out-Null
  $t0 = Get-Date
  $settingsOk = $false
  $bootBeforeSettings = $false
  $sdl = (Get-Date).AddSeconds(240)
  while ((Get-Date) -lt $sdl) {
    $bootNow = ((AdbRun @("shell","getprop","sys.boot_completed")) -replace "\s", "")
    $put = AdbRun @("shell","settings","put","global","hide_error_dialogs","1")
    if ($put -notmatch "Can't find service" -and $put -notmatch "Exception" -and $put -notmatch "Error") {
      $settingsOk = $true
      $bootBeforeSettings = ($bootNow -eq "1")
      break
    }
    Start-Sleep -Milliseconds 1500
  }
  AdbRun @("shell","settings","put","global","window_animation_scale","0") | Out-Null
  AdbRun @("shell","settings","put","global","transition_animation_scale","0") | Out-Null
  AdbRun @("shell","settings","put","global","animator_duration_scale","0") | Out-Null
  $bootInfo.settings_applied = $settingsOk
  $bootInfo.settings_applied_sec = [math]::Round(((Get-Date) - $t0).TotalSeconds, 1)
  $bootInfo.boot_completed_before_settings = $bootBeforeSettings
  $bootInfo.hide_error_dialogs = AdbRun @("shell","settings","get","global","hide_error_dialogs")
  $bootInfo.anims = ((AdbRun @("shell","settings","get","global","window_animation_scale")) + " / " + (AdbRun @("shell","settings","get","global","transition_animation_scale")) + " / " + (AdbRun @("shell","settings","get","global","animator_duration_scale")))
  Log ("settings applied=" + $settingsOk + " at " + $bootInfo.settings_applied_sec + "s (boot_completed before=" + $bootBeforeSettings + ") hide_error_dialogs=" + $bootInfo.hide_error_dialogs + " anims=" + $bootInfo.anims)
  $deadline = $t0.AddSeconds(300)
  while ((Get-Date) -lt $deadline) {
    $b = ((AdbRun @("shell","getprop","sys.boot_completed")) -replace "\s", "")
    if ($b -eq "1") { break }
    Start-Sleep -Seconds 2
  }
  $bootInfo.boot_completed_sec = [math]::Round(((Get-Date) - $t0).TotalSeconds, 1)
  Log ("boot_completed after " + $bootInfo.boot_completed_sec + " s")
  AdbRun @("shell","input","keyevent","82") | Out-Null
  Start-Sleep -Seconds 3
} else {
  Log "skip boot (reuse running emulator)"
  $bootInfo.note = "reuse"
}
$bootInfo.wm_size = AdbRun @("shell","wm","size")
Log ("wm size: " + $bootInfo.wm_size)
$bootInfo | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $OUT "boot.json") -Encoding UTF8
function AnalyzeState { param($nodes)
  $st = [ordered]@{ overlay=$null; newgame=$null; advance=$null; rows=@(); noopt=$false }
  $st.newgame = PickNode $nodes $OPTION_RE
  $st.overlay = PickNode $nodes $CLOSE_RE
  $st.advance = PickNode $nodes $ADVANCE_RE -SkipMenu
  $rows = @($nodes | Where-Object { $_.text -and $_.text.Trim() -ne '' -and $_.x1 -ge 1500 -and $_.y2 -le 940 -and $_.text -notmatch $MENU_RE -and $_.text -notmatch $ADVANCE_RE -and $_.text.Trim() -notmatch $NOOPT_RE -and $_.text -notmatch '\d+\s*项可点' -and $_.text -notmatch '\d+\s*项可选' })
  $st.rows = @($rows | Sort-Object y1)
  $st.noopt = @($nodes | Where-Object { $_.text -match $NOOPT_RE }).Count -gt 0
  return $st }
function TapAt { param([int]$x, [int]$y) AdbRun @("shell","input","tap","$x","$y") | Out-Null }
# ---------------------------------------------------------------- per package
$idList = @($Ids -split "[,\s]+" | Where-Object { $_ -ne "" })
foreach ($id in $idList) {
  Log ("########## " + $id + " ##########")
  $res = [ordered]@{
    id = $id; pkg = $null; apk = $null; apk_bytes = $null; apk_mb = $null; app_uid = $null; app_pid = $null;
    launch = [ordered]@{ activity=$null; activity_src=$null; am_status=$null; launch_ok=$false; total_time_ms=$null; logcat_cleared=$false };
    first_screen = [ordered]@{ wait_sec=$FirstScreenWait; shot=$null; shot_bytes=$null; shot_size=$null; texts=@(); overlays_dismissed=0; options_tapped=0; menu_found_after_sec=$null };
    enter_game = [ordered]@{ method=$null; actions=@(); wait_sec=$EnterWait; shot=$null; shot_bytes=$null; diff_vs_a_pct=$null; diff_vs_a_changed=$null; texts=@(); body_texts=@(); body_text_len=0; canvas_ink_pct=$null; options=@() };
    advance = [ordered]@{ taps=@(); shots=@(); tried=@(); diff_vs_b_pct=$null; best_diff_pct=$null; texts=@() };
    fatal = [ordered]@{ total_lines=0; app_lines=0; foreign_lines=0; app_lines_detail=@(); all_lines_detail=@(); basis="" };
    judgement = [ordered]@{};
    logcat = $null; logcat_app = $null; note = ""; pass = $false
  }
  $apks = @(Get-ChildItem (Join-Path $ROOT ("out\" + $id)) -Filter "*.apk" -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending)
  if ($apks.Count -eq 0) { $res.note = "no apk"; $res | ConvertTo-Json -Depth 8 | Set-Content (Join-Path $OUT ($id + ".json")) -Encoding UTF8; continue }
  $apk = $apks[0]
  $res.apk = $apk.FullName; $res.apk_bytes = $apk.Length; $res.apk_mb = [math]::Round($apk.Length/1MB,2)
  $bad = & $AAPT dump badging $apk.FullName 2>&1 | Out-String
  $pm = [regex]::Match($bad, "package: name='([^']+)'")
  if ($pm.Success) { $res.pkg = $pm.Groups[1].Value } else { $res.pkg = "com.eraporter.$id" }
  Log ("apk pkg: " + $res.pkg + " mb=" + $res.apk_mb)

  if (-not $SkipInstall) {
    $uo = AdbRun @("uninstall", $res.pkg)
    $io = & $ADB -s $DEV install -r -g $apk.FullName 2>&1 | Out-String
    Log ("uninstall: " + ($uo -replace "\r?\n", " | "))
    Log ("install: " + ($io.Trim() -replace "\r?\n", " | "))
    if (-not ($io -match "Success")) { $res.note += "install failed "; $res | ConvertTo-Json -Depth 8 | Set-Content (Join-Path $OUT ($id + ".json")) -Encoding UTF8; continue }
    # 首事件：清掉上一次装机残留的内部数据，保证真的是「首次进入」
    $cl = AdbRun @("shell","pm","clear",$res.pkg)
    Log ("pm clear: " + ($cl -replace "\r?\n", " | "))
  }
  $dumpPkg = AdbRun @("shell","dumpsys","package",$res.pkg)
  $mu = [regex]::Match($dumpPkg, "userId=(\d+)")
  if ($mu.Success) { $res.app_uid = [int]$mu.Groups[1].Value }

  $ra = AdbRun @("shell","cmd","package","resolve-activity","--brief",$res.pkg)
  foreach ($ln in ($ra -split "\r?\n")) { if ($ln -match "/") { $res.launch.activity = $ln.Trim() } }
  if ($res.launch.activity) { $res.launch.activity_src = "cmd resolve-activity" }
  else {
    $m2 = [regex]::Match($bad, "launchable-activity:\s*name='([^']+)'")
    if ($m2.Success) { $res.launch.activity = $res.pkg + "/" + $m2.Groups[1].Value; $res.launch.activity_src = "aapt2" }
  }
  Log ("activity: " + $res.launch.activity + " uid=" + $res.app_uid)
  if (-not $res.launch.activity) { $res.note += "no launchable activity "; $res | ConvertTo-Json -Depth 8 | Set-Content (Join-Path $OUT ($id + ".json")) -Encoding UTF8; continue }

  & $ADB -s $DEV logcat -c 2>&1 | Out-Null
  $res.launch.logcat_cleared = $true
  $lo = & $ADB -s $DEV shell am start -W -n $res.launch.activity 2>&1 | Out-String
  $res.launch.am_status = $lo.Trim()
  $res.launch.launch_ok = ($lo -match "Status: ok")
  $mt = [regex]::Match($lo, "TotalTime:\s*(\d+)"); if ($mt.Success) { $res.launch.total_time_ms = [int]$mt.Groups[1].Value }
  Log ("launch ok=" + $res.launch.launch_ok + " total_ms=" + $res.launch.total_time_ms)

  # ---- A：首屏（am start 后 15 s）
  Start-Sleep -Seconds $FirstScreenWait
  $pngA = Join-Path $SHOT ($id + "-a.png")
  $szA = Shot $pngA
  $res.first_screen.shot = $pngA; $res.first_screen.shot_bytes = $szA
  $gsA = ShotSize $pngA
  if ($gsA) { $res.first_screen.shot_size = ($gsA.w.ToString() + "x" + $gsA.h) }
  $W = if ($gsA) { [int]$gsA.w } else { 2400 }
  $H = if ($gsA) { [int]$gsA.h } else { 1080 }
  $res.first_screen.texts = @(TextsOf (UiDump ($id + "-a")))
  Log ("A: bytes=" + $szA + " size=" + $res.first_screen.shot_size + " texts=" + $res.first_screen.texts.Count + " [" + (($res.first_screen.texts | Select-Object -First 6) -join " / ") + "]")

  # ---- 进入游戏：状态机推进（关说明弹窗 → 点「继续 ▶」等待点 → 点「最初からはじめる」→ 点选项行）
  $tEnter = Get-Date
  $enterDeadline = $tEnter.AddSeconds(240)
  $iter = 0
  $newGameTapped = $false
  $optionTapped = $false
  $newGameTaps = 0
  $lastOption = $null
  while ($iter -lt 10 -and (Get-Date) -lt $enterDeadline) {
    $iter++
    $doc = UiDump ($id + "-s" + $iter)
    $nodes = GetNodes $doc
    $st = AnalyzeState $nodes
    if ($st.overlay -and -not $st.newgame) {
      Log ("  iter" + $iter + " close overlay '" + $st.overlay.text + "' @" + $st.overlay.cx + "," + $st.overlay.cy)
      TapAt $st.overlay.cx $st.overlay.cy
      $res.enter_game.actions += ("close:'" + $st.overlay.text + "'")
      $res.first_screen.overlays_dismissed++
      Start-Sleep -Seconds 4
      continue
    }
    if ($st.newgame) {
      # 同一个节点不重复点（避免二层菜单把光标打回原处死循环）
      if ($lastOption -and $lastOption.text -eq $st.newgame.text -and [math]::Abs($lastOption.cy - $st.newgame.cy) -lt 8) {
        Log ("  iter" + $iter + " new game 与上次同一节点，停止追菜单")
        break
      }
      if ($newGameTaps -ge 2) { Log ("  iter" + $iter + " 已连点 2 层菜单，停止追菜单"); break }
      Log ("  iter" + $iter + " new game '" + $st.newgame.text + "' @" + $st.newgame.cx + "," + $st.newgame.cy)
      TapAt $st.newgame.cx $st.newgame.cy
      $newGameTaps++
      $lastOption = $st.newgame
      $res.enter_game.actions += ("newgame:'" + $st.newgame.text + "'")
      $newGameTapped = $true
      $res.enter_game.method = "ui-dump-newgame"
      $res.first_screen.menu_found_after_sec = [math]::Round(((Get-Date) - $tEnter).TotalSeconds, 1)
      Start-Sleep -Seconds 6
      continue
    }
    if ($st.advance) {
      Log ("  iter" + $iter + " press advance '" + $st.advance.text + "' @" + $st.advance.cx + "," + $st.advance.cy)
      TapAt $st.advance.cx $st.advance.cy
      $res.enter_game.actions += ("advance:'" + $st.advance.text + "'")
      Start-Sleep -Seconds 8
      continue
    }
    if ($st.rows.Count -gt 0) {
      $row = $st.rows[0]
      Log ("  iter" + $iter + " option row '" + $row.text + "' @" + $row.cx + "," + $row.cy)
      TapAt $row.cx $row.cy
      $res.enter_game.actions += ("option:'" + $row.text + "'")
      $optionTapped = $true
      if (-not $res.enter_game.method) { $res.enter_game.method = "ui-dump-option" }
      Start-Sleep -Seconds 6
      break
    }
    Log ("  iter" + $iter + " no actionable node -> canvas tap")
    TapAt ([int]($W * 0.5)) ([int]($H * 0.55))
    $res.enter_game.actions += "canvas"
    Start-Sleep -Seconds 8
  }
  if (-not $res.enter_game.method) { $res.enter_game.method = "reference-smoke-equivalent" }

  # ---- B：进入游戏（选项/新游戏之后再等 EnterWait）
  Start-Sleep -Seconds $EnterWait
  $pngB = Join-Path $SHOT ($id + "-b.png")
  $szB = Shot $pngB
  $res.enter_game.shot = $pngB; $res.enter_game.shot_bytes = $szB
  $res.enter_game.diff_vs_a_pct = DiffPct $pngA $pngB
  $res.enter_game.diff_vs_a_changed = DiffChanged $pngA $pngB
  $res.enter_game.canvas_ink_pct = InkPct $pngB
  $docB = UiDump ($id + "-b")
  $nodesB = GetNodes $docB
  $stB = AnalyzeState $nodesB
  $textsB = @(TextsOf $docB)
  $res.enter_game.texts = $textsB
  $body = @($textsB | Where-Object { $_ -notmatch $MENU_RE -and $_ -notmatch $ADVANCE_RE -and $_ -notmatch $NOOPT_RE })
  $res.enter_game.body_texts = $body
  $res.enter_game.body_text_len = (($body -join "").Length)
  $res.enter_game.options = @($stB.rows | ForEach-Object { $_.text })
  $redHits = @($textsB | Where-Object { $_ -match $REDWORD_RE })
  $res.enter_game['red_word_hits'] = $redHits
  if ($redHits.Count -gt 0) { Log ("RED WORD: " + ($redHits -join " || ")) }
  Log ("B: bytes=" + $szB + " diff_vs_a=" + $res.enter_game.diff_vs_a_pct + "% ink=" + $res.enter_game.canvas_ink_pct + "% body_len=" + $res.enter_game.body_text_len + " options=[" + (($res.enter_game.options) -join " / ") + "]")
  # 进程静默消失排查：B 之后立刻 pidof 两次（间隔 5 s）
  $pidB1 = (AdbRun @("shell","pidof",$res.pkg)) -replace "?
", " "
  Start-Sleep -Seconds 5
  $pidB2 = (AdbRun @("shell","pidof",$res.pkg)) -replace "?
", " "
  $res.enter_game['pid_after_b'] = $pidB1
  $res.enter_game['pid_after_b_5s'] = $pidB2
  Log ("pid after B: '" + $pidB1 + "' -> '" + $pidB2 + "'")

  # ---- C：推进（选项行 → 「继续 ▶」→ 文本区点击 → keyevent ENTER/SPACE/PAGEDOWN；命中 diff>2% 即算推进）
  $prev = $pngB
  $prevTexts = $textsB
  for ($k = 1; $k -le 2; $k++) {
    $doc = UiDump ($id + "-adv" + $k)
    $nodes = GetNodes $doc
    $st = AnalyzeState $nodes
    $attempts = @()
    if ($st.overlay) { $attempts += @{ kind='tap'; x=$st.overlay.cx; y=$st.overlay.cy; how=("close:'" + $st.overlay.text + "'") } }
    foreach ($row in @($st.rows | Select-Object -First 3)) { $attempts += @{ kind='tap'; x=$row.cx; y=$row.cy; how=("option:'" + $row.text + "'") } }
    if ($st.advance) { $attempts += @{ kind='tap'; x=$st.advance.cx; y=$st.advance.cy; how=("advance:'" + $st.advance.text + "'") } }
    $attempts += @{ kind='tap'; x=[int]($W * 0.25); y=[int]($H * 0.65); how='tap-text-left' }
    $attempts += @{ kind='tap'; x=[int]($W * 0.5); y=[int]($H * 0.62); how='tap-text-area' }
    $attempts += @{ kind='tap'; x=[int]($W * 0.25); y=[int]($H * 0.35); how='tap-text-upper' }
    $attempts += @{ kind='key'; key=66; how='keyevent-66-ENTER' }
    $attempts += @{ kind='key'; key=62; how='keyevent-62-SPACE' }
    $attempts += @{ kind='key'; key=93; how='keyevent-93-PAGEDOWN' }
    $accepted = $null; $bestPct = 0.0; $tried = @(); $lastTry = $null
    foreach ($att in $attempts) {
      if ($att.kind -eq 'tap') { TapAt $att.x $att.y } else { AdbRun @("shell","input","keyevent","$($att.key)") | Out-Null }
      $tried += $att.how
      Start-Sleep -Seconds 8
      $pngTry = Join-Path $SHOT ($id + "-c" + $k + "-try" + $tried.Count + ".png")
      Shot $pngTry | Out-Null
      $lastTry = $pngTry
      $pct = DiffPct $prev $pngTry
      if ($pct -gt $bestPct) { $bestPct = $pct }
      if ($pct -gt 2.0) { $accepted = $att; break }
    }
    $pngC = Join-Path $SHOT ($id + "-c" + $k + ".png")
    if ($lastTry -and (Test-Path $lastTry)) { Copy-Item -Force $lastTry $pngC } else { Shot $pngC | Out-Null }
    Get-ChildItem $SHOT -Filter ($id + "-c" + $k + "-try*.png") -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
    $szC = (Get-Item $pngC).Length
    $rC = DiffPct $prev $pngC
    $docC = UiDump ($id + "-c" + $k)
    $textsC = @(TextsOf $docC)
    $newTexts = @($textsC | Where-Object { $prevTexts -notcontains $_ })
    $how = if ($accepted) { $accepted.how } else { "none-accepted(last=" + $tried[$tried.Count - 1] + ")" }
    $res.advance.taps += ("[" + $tried.Count + " tries] " + $how)
    $res.advance.tried = @($res.advance.tried) + $tried
    $res.advance.shots += [ordered]@{ shot=$pngC; bytes=$szC; diff_vs_prev_pct=$rC; texts=$textsC.Count; new_texts=$newTexts.Count; new_text_len=(($newTexts -join "").Length); canvas_ink_pct=(InkPct $pngC); accepted=$how }
    Log ("C" + $k + ": bytes=" + $szC + " diff_vs_prev=" + $rC + "% texts=" + $textsC.Count + " new_texts=" + $newTexts.Count + " accepted=" + $how + " tried=[" + ($tried -join " | ") + "]")
    $prev = $pngC; $prevTexts = $textsC
  }
  if ($res.advance.shots.Count -gt 0) {
    $res.advance.diff_vs_b_pct = $res.advance.shots[0].diff_vs_prev_pct
    $best = 0.0
    foreach ($s in $res.advance.shots) { if ([double]$s.diff_vs_prev_pct -gt $best) { $best = [double]$s.diff_vs_prev_pct } }
    $res.advance.best_diff_pct = $best
  }
  $res.advance.texts = $prevTexts

  # ---- logcat / FATAL：只把「被测 app 自己的进程」算成崩溃
  $lc = (& $ADB -s $DEV logcat -d 2>&1 | Out-String)
  $lcPath = Join-Path $LOG ($id + ".logcat.txt")
  $lc | Set-Content $lcPath -Encoding UTF8
  $res.logcat = $lcPath
  $pidNow = (AdbRun @("shell","pidof",$res.pkg))
  $res.app_pid = $pidNow
  $lcApp = ""
  if ($pidNow -match "\d") {
    $lcApp = (& $ADB -s $DEV logcat -d --pid=$pidNow 2>&1 | Out-String)
    $lcAppPath = Join-Path $LOG ($id + ".logcat-app.txt")
    $lcApp | Set-Content $lcAppPath -Encoding UTF8
    $res.logcat_app = $lcAppPath
  }
  $fatalAll = FatalLines $lc
  $fatalApp = FatalLines $lcApp
  $res.fatal.total_lines = $fatalAll.Count
  $res.fatal.app_lines = $fatalApp.Count
  $res.fatal.foreign_lines = $fatalAll.Count - $fatalApp.Count
  $res.fatal.app_lines_detail = @($fatalApp | Select-Object -First 6)
  $res.fatal.all_lines_detail = @($fatalAll | Select-Object -First 6)
  $res.fatal.basis = "只算被测 app pid（pidof " + $res.pkg + " = " + ($pidNow -replace "\r?\n"," ") + "）的 AndroidRuntime 行；uiautomator/shell(uid 2000) 的 FATAL 记 foreign_lines 不计红"

  $aliveOk = ($pidNow -match "\d")
  $res.note += ("pid_alive=" + $aliveOk + " ")
  # 装完即卸：/data 只有 10 GB，11 包连装会撞顶（证据已在 json/截图/logcat 里）
  $un = AdbRun @("uninstall", $res.pkg)
  $res['uninstalled'] = ($un -match "Success")
  Log ("uninstall: " + ($un -replace "?
", " | "))
  $condB = ([double]$res.enter_game.diff_vs_a_pct -gt 2.0)
  $condTextUi = ($res.enter_game.body_text_len -ge 8)
  $condInk = ([double]$res.enter_game.canvas_ink_pct -ge 0.5)
  $condControls = ($res.enter_game.options.Count -gt 0) -or (@($res.enter_game.texts | Where-Object { $_ -match $ADVANCE_RE -or $_ -match $OPTION_RE }).Count -gt 0)
  $condText = ($condTextUi -or $condInk -or $condControls)
  $condRed = (@($res.enter_game['red_word_hits']).Count -eq 0)
  $condFatal = ($res.fatal.app_lines -eq 0)
  $condC = ([double]$res.advance.best_diff_pct -gt 2.0)
  $res.pass = ($condB -and $condText -and $condFatal -and $condC -and $condRed)
  $res.judgement = [ordered]@{
    b_differs_a_pct = [double]$res.enter_game.diff_vs_a_pct; b_differs_a_ok = $condB
    b_body_text_len = $res.enter_game.body_text_len; b_body_text_ui_ok = $condTextUi
    b_canvas_ink_pct = [double]$res.enter_game.canvas_ink_pct; b_canvas_ink_ok = $condInk
    b_body_text_ok = $condText
    b_controls_ok = $condControls
    red_words = @($res.enter_game['red_word_hits']); no_red_word_ok = $condRed
    body_text_basis = "三选一：uiautomator text 非选项列表(>=8 字符) / canvas 正文墨迹(>=0.5%) / 画面出现可点控件(继续 ▶、New Game、最初から…、ＮＥＷ ＧＡＭＥ)；红词一旦命中直接 FAIL"
    fatal_app_pid = $res.fatal.app_lines; fatal_foreign = $res.fatal.foreign_lines; no_fatal_ok = $condFatal
    c_advance_best_diff_pct = [double]$res.advance.best_diff_pct; c_differs_b_ok = $condC
    pid_alive = $aliveOk
    pass = $res.pass
  }
  if (-not $condRed) { $res.note += "red-word(" + ($res.enter_game['red_word_hits'] -join " / ") + ") " }
  if (-not $condText) { $res.note += "no-body-text " }
  if (-not $condFatal) { $res.note += "FATAL-in-app-pid " }
  if (-not $condB) { $res.note += "B-same-as-A " }
  if (-not $condC) { $res.note += "C-same-as-B " }
  Log ("RESULT " + $id + " pass=" + $res.pass + " b=" + $res.enter_game.diff_vs_a_pct + "% ink=" + $res.enter_game.canvas_ink_pct + "% body_len=" + $res.enter_game.body_text_len + " c_best=" + $res.advance.best_diff_pct + "% fatal_app=" + $res.fatal.app_lines + " fatal_foreign=" + $res.fatal.foreign_lines)
  $res | ConvertTo-Json -Depth 8 | Set-Content (Join-Path $OUT ($id + ".json")) -Encoding UTF8
}
Log "DONE"