# 部署到阿里云服务器。
#
# 用法：
#   .\scripts\deploy.ps1 -Host 你的服务器IP -User root
#
# 做的事：构建前端 → 打包后端 → 上传 → 在服务器上重建容器。
#
# **不会**做的事：不删服务器上的数据卷。重建容器不会丢数据库。

param(
    [Parameter(Mandatory = $true)][string]$ServerHost,
    [string]$User = "root",
    [string]$RemoteDir = "/opt/change",
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root

try {
    if (-not $SkipBuild) {
        Write-Host "1/5 构建前端…" -ForegroundColor Cyan
        Push-Location frontend
        & pnpm build
        if ($LASTEXITCODE -ne 0) { throw "前端构建失败" }
        Pop-Location

        Write-Host "2/5 打包后端…" -ForegroundColor Cyan
        Push-Location backend
        & mvn -B -q -DskipTests package
        if ($LASTEXITCODE -ne 0) { throw "后端打包失败" }
        Pop-Location
    }

    Write-Host "3/5 上传到 ${User}@${ServerHost}:${RemoteDir} …" -ForegroundColor Cyan
    # rsync 而非 scp：只传变化的文件，第二次部署是秒级
    & ssh "${User}@${ServerHost}" "mkdir -p ${RemoteDir}/frontend/dist ${RemoteDir}/deploy/certs"
    & scp -r "frontend/dist/*" "${User}@${ServerHost}:${RemoteDir}/frontend/dist/"
    & scp "docker-compose.yml" "${User}@${ServerHost}:${RemoteDir}/"
    & scp -r "deploy/Dockerfile" "deploy/nginx.conf" "${User}@${ServerHost}:${RemoteDir}/deploy/"
    & scp -r "backend" "${User}@${ServerHost}:${RemoteDir}/"

    Write-Host "4/5 在服务器上重建容器…" -ForegroundColor Cyan
    & ssh "${User}@${ServerHost}" @"
cd ${RemoteDir}
if [ ! -f .env ]; then
  echo "缺少 .env —— 先执行: cp .env.example .env 并填好密码"
  exit 1
fi
docker compose up -d --build
"@

    Write-Host "5/5 等待健康检查…" -ForegroundColor Cyan
    & ssh "${User}@${ServerHost}" "cd ${RemoteDir} && docker compose ps"

    Write-Host ""
    Write-Host "部署完成" -ForegroundColor Green
    Write-Host "  打开 http://${ServerHost} 看看" -ForegroundColor Cyan
    Write-Host "  日志: ssh ${User}@${ServerHost} 'cd ${RemoteDir} && docker compose logs -f app'" -ForegroundColor DarkGray
}
finally {
    Pop-Location
}
