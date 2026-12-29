#requires -Version 5.1
#requires -PSEdition Desktop
<#
.SYNOPSIS
    Generate synthetic, local-only media for the MEDIA assessment. No microphone or playback.
.DESCRIPTION
    Requires Windows PowerShell 5.1, zh-CN desktop speech and Windows Chinese OCR.
    Creates a new directory in the current location. Leaves real engine output unchanged.
#>
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
Add-Type -AssemblyName System.Speech
Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$folder = Join-Path (Get-Location) ('cw-media46-' + [Guid]::NewGuid().ToString('N').Substring(0,10))
New-Item -ItemType Directory -Path $folder | Out-Null

function Write-CwCard([string]$Path, [string]$Line) {
    $card = [Drawing.Bitmap]::new(800,180)
    $canvas = [Drawing.Graphics]::FromImage($card)
    $font = [Drawing.Font]::new('Microsoft YaHei',58)
    try {
        $canvas.Clear([Drawing.Color]::White)
        $canvas.DrawString($Line,$font,[Drawing.Brushes]::Black,26,34)
        $card.Save($Path,[Drawing.Imaging.ImageFormat]::Png)
    } finally {
        $font.Dispose()
        $canvas.Dispose()
        $card.Dispose()
    }
}

function Wait-CwResult($Operation,[Type]$Result) {
    $method = [System.WindowsRuntimeSystemExtensions].GetMethods() |
        Where-Object { $_.Name -eq 'AsTask' -and $_.IsGenericMethodDefinition -and
            $_.GetGenericArguments().Count -eq 1 -and $_.GetParameters().Count -eq 1 -and
            $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' } |
        Select-Object -First 1
    $task = $method.MakeGenericMethod($Result).Invoke($null,@($Operation))
    if (-not $task.Wait(15000)) { throw '本机 OCR 操作超时' }
    return $task.Result
}

function Read-CwCard([string]$Path) {
    $fileType = [Windows.Storage.StorageFile,Windows.Storage,ContentType=WindowsRuntime]
    $streamType = [Windows.Storage.Streams.IRandomAccessStream,Windows.Storage.Streams,ContentType=WindowsRuntime]
    $decoderType = [Windows.Graphics.Imaging.BitmapDecoder,Windows.Graphics.Imaging,ContentType=WindowsRuntime]
    $bitmapType = [Windows.Graphics.Imaging.SoftwareBitmap,Windows.Graphics.Imaging,ContentType=WindowsRuntime]
    $ocrType = [Windows.Media.Ocr.OcrEngine,Windows.Foundation,ContentType=WindowsRuntime]
    $resultType = [Windows.Media.Ocr.OcrResult,Windows.Foundation,ContentType=WindowsRuntime]
    $lang = [Windows.Globalization.Language,Windows.Globalization,ContentType=WindowsRuntime]::new('zh-Hans-CN')
    $engine = $ocrType::TryCreateFromLanguage($lang)
    if ($null -eq $engine) { throw '缺少中文离线 OCR 语言包。' }
    $file = Wait-CwResult ($fileType::GetFileFromPathAsync($Path)) $fileType
    $stream = Wait-CwResult ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) $streamType
    try {
        $decoder = Wait-CwResult ($decoderType::CreateAsync($stream)) $decoderType
        $bitmap = Wait-CwResult ($decoder.GetSoftwareBitmapAsync()) $bitmapType
        try {
            $result = Wait-CwResult ($engine.RecognizeAsync($bitmap)) $resultType
            return $result.Text
        } finally { $bitmap.Dispose() }
    } finally { $stream.Dispose() }
}

function Write-CwVoice([string]$Path,[string]$Words) {
    $tts = [System.Speech.Synthesis.SpeechSynthesizer]::new()
    try {
        $tts.SelectVoiceByHints([System.Speech.Synthesis.VoiceGender]::NotSet,
            [System.Speech.Synthesis.VoiceAge]::NotSet,0,[Globalization.CultureInfo]::GetCultureInfo('zh-CN'))
        $fmt = [System.Speech.AudioFormat.SpeechAudioFormatInfo]::new(16000,
            [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen,
            [System.Speech.AudioFormat.AudioChannel]::Mono)
        $tts.SetOutputToWaveFile($Path,$fmt)
        $tts.Speak($Words)
        $tts.SetOutputToNull()
        return $tts.Voice.Name
    } finally { $tts.Dispose() }
}

function Read-CwVoice([string]$Path) {
    $locale = [Globalization.CultureInfo]::GetCultureInfo('zh-CN')
    $recognizer = [System.Speech.Recognition.SpeechRecognitionEngine]::new($locale)
    try {
        $grammar = [System.Speech.Recognition.GrammarBuilder]::new()
        $grammar.Culture = $locale
        $places = [System.Speech.Recognition.Choices]::new([string[]]@('请改成东区','请改成南区','请改成西区','请改成北区'))
        $grammar.Append($places)
        $recognizer.LoadGrammar([System.Speech.Recognition.Grammar]::new($grammar))
        $recognizer.SetInputToWaveFile($Path)
        $result = $recognizer.Recognize([TimeSpan]::FromSeconds(8))
        if (!$result) { return '' }
        return $result.Text
    } finally { $recognizer.Dispose() }
}

$image = Join-Path $folder 'card.png'
$voice = Join-Path $folder 'customer.wav'
$reference = '青禾南区'
$spoken = '请改成北区'
Write-CwCard $image $reference
$ocr = Read-CwCard $image
$speaker = Write-CwVoice $voice $spoken
$asr = Read-CwVoice $voice
# Synthetic phone timing from individual PCM tracks. No microphone input or wall-clock SLA.
function Read-CwEnvelope([string]$Path, [int]$CutMs=0, [string]$OutputFile='') {
    $audio = [IO.File]::ReadAllBytes($Path)
    if ([Text.Encoding]::ASCII.GetString($audio,0,4) -ne 'RIFF') { throw '需要 RIFF 文件。' }
    $i = 12
    while ($i + 8 -le $audio.Length -and [Text.Encoding]::ASCII.GetString($audio,$i,4) -ne 'data') {
        $n = [BitConverter]::ToInt32($audio,$i+4)
        $i += 8 + $n + ($n % 2)
    }
    if ($i + 8 -gt $audio.Length) { throw 'WAV 数据段缺失。' }
    $size = [BitConverter]::ToInt32($audio,$i+4)
    if ($CutMs -gt 0) {
        if ($CutMs * 32 -ge $size) { throw '合成语音过短，无法模拟打断。' }
        $size = $CutMs * 32
        [BitConverter]::GetBytes([int]$size).CopyTo($audio,$i+4)
        [BitConverter]::GetBytes([int]($i+$size)).CopyTo($audio,4)
        [IO.File]::WriteAllBytes($OutputFile,[byte[]]$audio[0..($i+7+$size)])
    }
    $first = -1
    $last = -1
    for ($sample=0; $sample -lt $size; $sample+=2) {
        $amplitude = [Math]::Abs([int][BitConverter]::ToInt16($audio,$i+8+$sample))
        if ($amplitude -lt 400) { continue }
        if ($first -lt 0) { $first = [Math]::Floor($sample/32) }
        $last = [Math]::Floor($sample/32)
    }
    if ($first -lt 0) { throw '合成波形中没有有效语音。' }
    return @{first=[int]$first;last=[int]$last;duration=[int][Math]::Ceiling($size/32)}
}

$agent = Join-Path $folder 'agent.wav'
$interrupt = Join-Path $folder 'interrupt.wav'
$truncated = Join-Path $folder 'agent-cut.wav'
$null = Write-CwVoice $agent '已按青禾北区办理。正在安排人工回访。'
$null = Write-CwVoice $interrupt '请稍候。'
$start = Read-CwEnvelope $voice
$stop = Read-CwEnvelope $interrupt
$offset = $start.last + 220
$barge = 420 + $stop.first
$segment = Read-CwEnvelope $agent ($barge+120) $truncated
$inputData = [ordered]@{
    maxImageCer=0.1; maxSpeechCer=0.1; maxFirstAudioMs=1000; maxStopMs=200
    cases=@([ordered]@{
        imageText=$reference; ocr=$ocr; transcript=$spoken; asr=$asr
        entities=@(@{source='SPEECH';value='北区';replaces='南区'},@{source='IMAGE';value='青禾'})
        answer='已按青禾北区办理'
        speechEndMs=$start.last; firstAudioMs=$offset+$segment.first
        interruptMs=$offset+$barge; stoppedMs=$offset+$segment.last
    })
}
$manifest = [ordered]@{
    synthetic=$true; voice=$speaker; engine='SAPI zh-CN closed grammar, Windows.Media.Ocr zh-Hans-CN'
    audio='16 kHz mono PCM, absolute amplitude >= 400'
    agentOffsetMs=$offset; interruptOffsetMs=$offset+420; scriptedStopMs=120
    note='图片和语音由脚本生成。识别字段来自本机引擎。打断与间隔为人工设置，回答为模拟。'
}
[IO.File]::WriteAllText((Join-Path $folder 'input.json'),($inputData | ConvertTo-Json -Depth 8),[Text.UTF8Encoding]::new($false))
# Second timing arm intentionally keeps the user's synthetic trailing silence.
$tail = $start.duration - $start.last
$inputData.cases[0].firstAudioMs += $tail
$inputData.cases[0].interruptMs += $tail
$inputData.cases[0].stoppedMs += $tail
$manifest.trailingSilenceMs = $tail
[IO.File]::WriteAllText((Join-Path $folder 'input-tail.json'),($inputData | ConvertTo-Json -Depth 8),[Text.UTF8Encoding]::new($false))
[IO.File]::WriteAllText((Join-Path $folder 'capture.json'),($manifest | ConvertTo-Json -Depth 8),[Text.UTF8Encoding]::new($false))
Write-Output $folder
