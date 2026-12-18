# Run from the repository root after compiling the app's debug Kotlin classes.
$ErrorActionPreference='Stop'
$root = '.tools/nav-bench'
$source = 'scripts/nav-resample'
$cpp = 'app/src/main/cpp'
$jdk = '.tools/jdk17'
$zig = "$root/py/ziglang/zig.exe"
$env:ZIG_GLOBAL_CACHE_DIR = "$PWD/$root/zig-global"
$env:ZIG_LOCAL_CACHE_DIR = "$PWD/$root/zig-local"
$env:PYTHONPATH = "$PWD/$root/py"
$env:OPENBLAS_NUM_THREADS = '1'
$flags = @('-std=c++17','-O2','-DRESAMPLER_OUTER_NAMESPACE=oboe','-D_USE_MATH_DEFINES','-include','cstdint',"-I$cpp","-I$jdk/include","-I$jdk/include/win32")
$dll = 'carptocar_oboe_resampler.dll'
$stdlib = (Get-ChildItem ".tools/gradle-user-home/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.0.21" -Recurse -Filter 'kotlin-stdlib-2.0.21.jar' | Select-Object -First 1).FullName
$env:CLASSPATH = "$root;app/build/tmp/kotlin-classes/debug;$stdlib"

if (!$stdlib -or !(Test-Path 'app/build/tmp/kotlin-classes/debug/io/github/shaonialife/carptocar/audio/OboeSpeechResampler.class')) {
    throw 'Build debug Kotlin classes with build-local.ps1 first'
}
New-Item -ItemType Directory -Force -Path "$root/best","$root/linear" | Out-Null
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$source/prompts.ps1"
if ($LASTEXITCODE) {throw 'Failed to synthesize prompts'}
& "$jdk/bin/javac.exe" -encoding UTF-8 -d $root "$source/NavProbe.java"
if ($LASTEXITCODE) {throw 'Failed to build JVM probe'}
python "$source/quality.py" prepare
if ($LASTEXITCODE) {throw 'Failed to prepare input'}
$oboe = (Get-ChildItem "$cpp/oboe" -Filter '*.cpp').FullName
& $zig c++ @flags -shared "$cpp/OboeSpeechResampler.cpp" @oboe -o "$root/best/$dll"
if ($LASTEXITCODE) {throw 'Failed to build Oboe JNI'}
& $zig c++ @flags -UNDEBUG "$source/linear_3x_test.cpp" -o "$root/test.exe"
if ($LASTEXITCODE) {throw 'Failed to build linear test'}
& "$root/test.exe"
if ($LASTEXITCODE) {throw 'Linear assertions failed'}
& $zig c++ @flags -shared "$source/linear_jni.cpp" -o "$root/linear/$dll"
if ($LASTEXITCODE) {throw 'Failed to build linear JNI'}
foreach ($method in 'best','linear') {
    & "$jdk/bin/java.exe" "-Djava.library.path=$root/$method" NavProbe render "$root/$method"
    if ($LASTEXITCODE) {throw "Render failed for $method"}
}
python "$source/quality.py" report
if ($LASTEXITCODE) {throw 'Failed to analyze output'}
python -u "$source/timing.py"
if ($LASTEXITCODE) {throw 'Failed to measure timing'}
