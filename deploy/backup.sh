# 每日备份 MySQL。
#
# 装到服务器上：
#   crontab -e
#   0 3 * * * /opt/change/deploy/backup.sh >> /var/log/change-backup.log 2>&1
#
# 保留 7 天。备份文件在容器挂载的 deploy/backup 目录里。

#!/bin/sh
set -eu

BACKUP_DIR="/opt/change/deploy/backup"
KEEP_DAYS=7
STAMP=$(date +%Y%m%d-%H%M%S)
FILE="${BACKUP_DIR}/change-${STAMP}.sql.gz"

# 从 .env 读密码，不写死在脚本里
. /opt/change/.env

mkdir -p "$BACKUP_DIR"

# 用容器的 mysqldump，不用在宿主机装 mysql 客户端
docker exec change-mysql mysqldump \
    -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" \
    --single-transaction --quick --default-character-set=utf8mb4 \
    change | gzip > "$FILE"

echo "[$(date '+%F %T')] 备份完成 $FILE ($(du -h "$FILE" | cut -f1))"

# 删掉过期的
find "$BACKUP_DIR" -name 'change-*.sql.gz' -mtime +${KEEP_DAYS} -delete
echo "[$(date '+%F %T')] 已清理超过 ${KEEP_DAYS} 天的备份"
