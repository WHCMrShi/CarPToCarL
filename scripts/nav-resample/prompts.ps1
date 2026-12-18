# Run with Windows PowerShell 5.1 and the three zh-CN voices installed.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$synthType = [Windows.Media.SpeechSynthesis.SpeechSynthesizer,Windows.Media.SpeechSynthesis,ContentType=WindowsRuntime]
$streamType = [Windows.Media.SpeechSynthesis.SpeechSynthesisStream,Windows.Media.SpeechSynthesis,ContentType=WindowsRuntime]
# PowerShell 5.1 needs the AsTask<TResult>(IAsyncOperation<TResult>) overload.
$asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Length -eq 1 -and $_.GetGenericArguments().Length -eq 1
} | Select-Object -First 1
$readSpeech = $asTask.MakeGenericMethod($streamType)
$outputDir = New-Item -ItemType Directory -Force -Path (Join-Path $PSScriptRoot '..\..\.tools\nav-bench\voices')
$names = 'Microsoft Huihui', 'Microsoft Yaoyao', 'Microsoft Kangkang'
$prompts = '前方三百米，右转进入新市路。', '直行通过路口。随后驶入隧道。', '前方限速四十，请减速慢行。'
$synth = $synthType::new()
try {
    for ($i = 0; $i -lt $names.Count; $i++) {
        $voice = $synthType::AllVoices | Where-Object DisplayName -eq $names[$i] | Select-Object -First 1
        if (!$voice) { throw "Missing voice $($names[$i])" }
        $synth.Voice = $voice
        for ($j = 0; $j -lt $prompts.Count; $j++) {
            $name = 'voice{0}-{1}.wav' -f ($i + 1), ($j + 1)
            $task = $readSpeech.Invoke($null, @($synth.SynthesizeTextToStreamAsync($prompts[$j])))
            $stream = $task.GetAwaiter().GetResult()
            try {
                $reader = [IO.BinaryReader]::new([IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($stream))
                try { $wav = $reader.ReadBytes([int]$stream.Size) } finally { $reader.Dispose() }
            } finally { $stream.Dispose() }
            $rate = [BitConverter]::ToInt32($wav, 24)
            if ($rate -ne 16000 -or [BitConverter]::ToInt16($wav, 20) -ne 1 -or
                [BitConverter]::ToInt16($wav, 22) -ne 1 -or [BitConverter]::ToInt16($wav, 34) -ne 16) {
                throw "$($names[$i]) returned $rate Hz. Expected 16000 Hz mono PCM16."
            }
            [IO.File]::WriteAllBytes((Join-Path $outputDir.FullName $name), $wav)
            "$name  $($names[$i])  $($prompts[$j])"
        }
    }
} finally { $synth.Dispose() }
