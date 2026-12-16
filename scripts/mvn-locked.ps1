# 带互斥锁的 Maven 包装脚本。
#
# ## 为什么需要它
#
# 后端测试共用 `backend/target/data/*.db` 与 `backend/target/classes`（有一批
# 测试类把 `spring.datasource.url` 写死成 `${user.dir}/target/data/xxx.db`）。
# 两个 agent 同时在 backend 里跑 `mvn test` 会互相踩：同一个 SQLite 文件被两个
# JVM 同时迁移/写入，表现为随机 `database is locked` 或莫名其妙的断言失败。
#
# 所以约定：**任何会写 backend/target 的 Maven 命令都走这个脚本**。
# 它用「创建目录」做原子锁（New-Item -ItemType Directory 在已存在时报错），
# 拿到锁才跑，跑完无论成败都释放。锁在仓库根的 `.mvn-lock`（已 gitignore）。
#
# 用法（在任意目录）：
#   powershell -File scripts/mvn-locked.ps1 -o test -Dtest=DocumentChunkerTest
#   powershell -File scripts/mvn-locked.ps1 -o clean test
#
# 注意：参数原样传给 mvn，所以 `-Dtest=...` 这种带等号的写法不会被 PowerShell 拆开。

$ErrorActionPreference = 'Stop'

# 不用 param(...) 接收参数：PowerShell 会把 `-o` / `-Dtest=...` 当成本脚本的
# 命名参数去解析（`-o` 与公共参数 -OutVariable 冲突，直接报 AmbiguousParameter）。
# 没有 param 块时，所有参数原样进 $args，再原样转发给 mvn。
$MvnArgs = $args

$root = Split-Path -Parent $PSScriptRoot
$backend = Join-Path $root 'backend'
$lock = Join-Path $root '.mvn-lock'
$mvn = 'E:\maven\apache-maven-3.9.4-bin\apache-maven-3.9.4\bin\mvn.cmd'

if (-not $env:JAVA_HOME) {
    $env:JAVA_HOME = 'C:\Users\alpaca\.jdks\openjdk-25.0.2'
}

$deadline = (Get-Date).AddMinutes(25)
$got = $false
while (-not $got) {
    try {
        New-Item -ItemType Directory -Path $lock -ErrorAction Stop | Out-Null
        $got = $true
    } catch {
        if ((Get-Date) -gt $deadline) {
            throw "等待 Maven 锁超时（$lock 一直被占用）。确认没有卡死的 mvn 进程后手工删除该目录。"
        }
        Start-Sleep -Seconds 3
    }
}

try {
    "pid=$PID started=$(Get-Date -Format o) args=$($MvnArgs -join ' ')" |
        Set-Content -Path (Join-Path $lock 'owner.txt') -Encoding UTF8
    Push-Location $backend
    try {
        & $mvn @MvnArgs
        $code = $LASTEXITCODE
    } finally {
        Pop-Location
    }
} finally {
    Remove-Item -Recurse -Force $lock -ErrorAction SilentlyContinue
}

exit $code
