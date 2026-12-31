# 小服务器部署与恢复演练

目标是从 Windows 操作一台 Linux 主机，部署模拟账本，读懂服务状态，暂停和恢复投递，并通过数据库查询确认只入账一次。

**配置建议**　2 核 2 GB 可以作为单人练习的起点。这里给 Java 容器 512 MiB 内存上限，给 PostgreSQL 容器 384 MiB 上限，CPU 上限分别为 1.0 和 0.75 核。两者的合计内存上限是 896 MiB。操作系统、Docker、文件缓存、其他服务和构建过程还会消耗资源。若还要同时常驻地图、浏览器任务或调用云端模型的 Agent，建议 2 核 4 GB 起步。没有在你的云主机上实测，本地推理的需求还取决于模型和运行时。

只使用合成账户。不要在演示里填写任何真实业务数据或账号。默认部署只把 Web 端口绑定到服务器回环地址，数据库不发布端口。不要把 8080、5432 或 55432 加入公网入站规则。使用受支持的新版 Docker Engine，旧版本对回环地址的暴露存在已知限制，见 [Docker 端口说明](https://docs.docker.com/engine/network/port-publishing/)。

## 1 · 准备服务器

一台可通过 SSH 连接的 Ubuntu 24.04 LTS x86-64 主机即可。先按 [Ubuntu OpenSSH 指南](https://ubuntu.com/server/docs/service-openssh/)配置密钥登录，通过云厂商控制台核对首次登录时的主机指纹。下面用 `labbox` 代指你已经配好的 SSH 主机别名，也可以换成实际的 `用户名@服务器地址`。不要把密码、私钥或 .env 内容发到聊天或 GitHub。

Windows PowerShell 中先登录并查看环境。

~~~powershell
ssh labbox
~~~

在 Linux 终端中运行。Docker 尚未安装时按 [官方 Ubuntu 指南](https://docs.docker.com/engine/install/ubuntu/)安装 Docker Engine 和 Compose 插件。命令假设当前用户可以执行 Docker，若需要请在 Docker 命令前使用 `sudo`。无需开放 Docker 守护进程的网络接口。

~~~sh
uname -m
nproc
free -h
df -h /
docker version
docker compose version
python3 --version
~~~

## 2 · 把构建移到本地

[下载部署包](https://github.com/Okhffrdsdvbb/ledger-replay/releases/latest/download/ledger-replay-deploy.tar.gz)和[校验文件](https://github.com/Okhffrdsdvbb/ledger-replay/releases/latest/download/ledger-replay-deploy.tar.gz.sha256)，将它们保存在同一目录。压缩包含已编译的 JAR、Compose 配置、练习脚本和本文档。凭据在你的服务器首次运行时生成。

有现成部署包和校验文件时，直接在两份文件所在目录执行 `scp`。从源码重新生成时，在安装好 JDK 21、Maven 3.9+ 和 Python 3.10+ 的开发机上执行以下命令。完整的 PostgreSQL 测试见项目首页。

~~~powershell
mvn -B -ntp package -DskipTests
python scripts/pack.py
Set-Location target
scp ledger-replay-deploy.tar.gz ledger-replay-deploy.tar.gz.sha256 labbox:~/
~~~

下面回到服务器。校验文件用于检测传输损坏。第一次部署时选择空目录，已有安装时先阅读下方升级说明。

~~~sh
cd ~
sha256sum -c ledger-replay-deploy.tar.gz.sha256
tar -tzf ledger-replay-deploy.tar.gz
tar -xzf ledger-replay-deploy.tar.gz
cd ledger-replay
python3 scripts/configure.py
docker compose config -q
docker compose up -d --build
docker compose ps
python3 scripts/probe.py
docker compose stats --no-stream
~~~

`configure.py` 首次生成本地 .env，重复执行会保留该文件。请不要把 `docker compose config` 的完整输出公开，它可能包含展开后的变量。`-q` 只做配置检查。第一次启动需要网络拉取 PostgreSQL 和 Java 运行时镜像。

## 3 · 通过 SSH 访问

在 Windows 新开一个 PowerShell，保持这个窗口运行。用浏览器打开 [本机 18080 端口](http://127.0.0.1:18080/)。如果远端将 `LAB_PORT` 改为其他值，修改命令末尾的远端端口。

~~~powershell
ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:18080:127.0.0.1:8080 labbox
~~~

点击 `Race 8 copies`、`Repeat request`、`Change +1 cent`。预期得到 1 张新回执、8 次重放和 1 次冲突，最后一条返回 HTTP 409。关闭 SSH 窗口只关闭转发，不会停止服务器上的容器。

## 4 · 制造一次可恢复的积压

在服务器的 `~/ledger-replay` 中执行。以下命令只操作这套实验。每次使用新编号，保存打印出来的 key，后面还要用到。需要 Docker 管理权限时，可以将第一条启动命令中的 `RELAY_ENABLED=false docker` 换为 `sudo env RELAY_ENABLED=false docker`。

~~~sh
key="drill-$(date +%s)"
echo "$key"
RELAY_ENABLED=false docker compose up -d --no-deps --force-recreate app
python3 scripts/probe.py --key "$key" --paused
docker compose logs --tail 30 app
docker compose exec -T db psql -U ledger -d ledger -c 'SELECT * FROM ledger_audit'
~~~

此时账本已记账，但后台还没有消费事件。应看到 `healthy=true`、`converged=false`，至少一条事件尚未处理。再重建应用容器，让后台恢复。两次脚本输出中的 receipt ID 应相同。

~~~sh
docker compose up -d --no-deps --force-recreate app
python3 scripts/probe.py --key "$key" --expect-replay
docker compose exec -T db psql -U ledger -d ledger -c 'SELECT * FROM ledger_audit'
docker compose stats --no-stream
~~~

如果刚重建容器时连接失败，先查看 `docker compose ps` 和 `docker compose logs --tail 60 app db`。脚本会等待数据库迁移和应用就绪。不要改变该请求的 key 盲目重试。

## 5 · 练习重启、备份和停止

下列备份仅包含模拟数据。先确认磁盘空间，并使用新的文件名。备份后检查文件并在独立临时库中验证恢复，避免覆盖原始账本。

~~~sh
# 停止写入，避免比对时原库继续变化。保持 db 容器运行。
docker compose stop app
backup="ledger-$(date +%Y%m%d-%H%M%S).dump"
docker compose exec -T db pg_dump -U ledger -d ledger -Fc > "$backup"
test -s "$backup" && ls -lh "$backup"
checkdb="restore_$(date +%s)"
docker compose exec -T db createdb -U ledger "$checkdb"
docker compose exec -T db pg_restore -U ledger --exit-on-error -d "$checkdb" < "$backup"
docker compose exec -T db psql -U ledger -d "$checkdb" -c 'SELECT * FROM ledger_audit'
(
  set -eu
  for name in ledger "$checkdb"; do
    docker compose exec -T db psql -XqAt -v ON_ERROR_STOP=1 -U ledger -d "$name" < scripts/verify_restore.sql > "$backup.$name.rows"
    test -s "$backup.$name.rows"
  done
  cmp "$backup.ledger.rows" "$backup.$checkdb.rows"
  echo "原库与恢复库的六张业务表和对账结果一致"
)
docker compose restart db
docker compose up -d --wait db
docker compose up -d app
python3 scripts/probe.py --key "$key" --expect-replay
~~~

在同一个 Shell 保留前文的 `key`。检查临时库名后，可按需清理自己创建的临时库。用 `docker compose stop` 暂停整套服务，用 `docker compose up -d` 重启，或用 `docker compose down` 删除容器并保留数据库卷。切勿误删数据卷或 .env 文件。升级前备份，保留当前可运行版本与凭据。若新版本带有数据库迁移，应先在备份副本上验证，不要假定旧程序一定兼容新表结构。

`verify_restore.sql` 在同一个只读快照内检查对账结果，再按主键导出六张业务表。两边都通过且 `cmp` 没有差异才会打印一致。如果报错，请保留备份和输出，先调查是导出失败、表内容不同，还是原库仍有其他写入。上述比对不覆盖数据库权限和配置。备份、.rows 与 .env 都不应提交到 Git。

## 6 · 判断要不要加内存

在没有其他写入者时，在一个 SSH 窗口运行 `python3 scripts/load.py --keys 240 --workers 4`，另一个窗口执行 `docker compose stats`、`free -h` 和 `vmstat 1`。记录空闲和负载时的容器占用、主机 available 内存、是否持续交换以及脚本的 p95 延迟。`docker inspect --format '{{.State.OOMKilled}}' "$(docker compose ps -q app)"` 可检查当前应用容器的 OOM 状态。上限不是预估用量，详见 [Docker 资源约束](https://docs.docker.com/engine/containers/resource_constraints/)。

轻负载能稳定运行时，无需为了这两个练习单独升级。若多个服务常驻导致内存紧张，先停掉不用的服务，再考虑升级。Agent 使用远端 API 时仍要给调用次数、日志容量和费用设置上限。不要把模型密钥写入仓库或放进这个没有认证的演示页面。
