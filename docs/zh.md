# Ledger Replay · 并发转账与故障恢复实验

[项目首页](../README.md) · [技术设计](protocol.md) · [原始实验数据](../evidence/README.md) · [小服务器部署](deploy.md)

## 先想一个问题

客户端转账后突然断线。数据库可能已经提交，也可能在扣款后被迫回滚。客户端无法从断线本身判断发生了哪一种情况。如果它换一个编号再次请求，就可能多扣一次。这个项目把两种故障都做成了可重复执行的测试。

所有数据都是模拟账户，金额用整数分表示。演示没有身份认证，只供本机或 SSH 隧道访问。

## 双击看并发顺序

[下载离线回放页面](https://github.com/Okhffrdsdvbb/ledger-replay/releases/latest/download/ledger-timeline.html)并在浏览器打开。点右上角的中文按钮，切到第 10 轮。账户 3 起初只有 56,000 分。C 要从它扣除 65,000 分，记录显示余额不足。D 要给它汇入 30,000 分。如果 D 先执行，余额就变成了 86,000 分，这一轮剩下的成功转账没有从账户 3 支出，C 的拒绝就无法解释。

![第 10 轮的合法顺序和反例](timeline-zh.png)

点 C 再点「下一步选 C」，现在 D 就可以执行了。再点「完成」，检查 16 个账户的合计和最终余额。切换到「让原请求最后执行」，重放请求在原请求发起前已经返回，合法顺序数降为零。这个时间调整只用于构造反例，原始记录没有改动。

每轮有 8 个带编号的请求。相同的参数也按不同调用分别计数。程序把已经放进顺序的请求集合压成 8 个二进制位，先检查时间约束、余额和回执，再计算剩余合法顺序数。50 轮实录中，每轮有 24 至 720 种解释。测试另外逐轮枚举 40,320 种排列，核对两种方法得到的每一个顺序。详见[算法与边界](timeline.md)。

## 不装数据库也能先做的实验

在 Windows PowerShell 中进入项目根目录。使用 Python 3.10 及以上，下面的命令不需要下载依赖。

~~~powershell
python scripts/test_history.py -v
python scripts/history.py --check evidence/history.json.gz
python scripts/test_orders.py -v
python scripts/timeline.py
~~~

第一条故意构造不可能成立的交易记录，验证检查器能否发现问题。第二条回放 50 轮共 400 次真实 HTTP 调用，核对开始时间、完成时间、回执和余额。第三条检查全部可行顺序，第四条用本地证据重新生成 `target/ledger-timeline.html`。能解释这些样本不等于证明任意并发都正确。

## 自己启动

准备好 JDK 21、Maven 3.9+、Docker Compose v2 和 Python 3.10+。要在云主机运行，见[部署与恢复演练](deploy.md)。

~~~powershell
python scripts/configure.py
mvn -B -ntp package -DskipTests
docker compose up -d --build
python scripts/probe.py
~~~

打开 [127.0.0.1:8080](http://127.0.0.1:8080)。新建的模拟账户各有 100,000 分。点击 `Race 8 copies`，同一笔 1,300 分的转账会同时提交八次。再点 `Repeat request` 和 `Change +1 cent`。应有 1 张新回执、8 次重放、1 次参数冲突，账户 1 和 2 分别剩 98,700 和 101,300 分。

在干净、无人写入的实验环境中再试两条命令。

~~~powershell
python scripts/history.py --rounds 10 --save target/trace.json.gz
python scripts/load.py --keys 240 --workers 4
~~~

## 运行 15 项数据库集成测试

在项目根目录执行，下面的 PostgreSQL 只把端口开放到本机。测试会创建名字随机的专用 schema，并在结束后只清理这个 schema。

~~~powershell
python scripts/configure.py
docker compose -f compose.yaml -f compose.test.yaml up -d --wait db
$env:DB_URL = 'jdbc:postgresql://127.0.0.1:55432/ledger'
$env:DB_USER = 'ledger'
$env:DB_PASSWORD = ((Get-Content .env | Where-Object { $_ -match '^DB_PASSWORD=' }) -split '=',2)[1]
mvn -B -ntp verify
docker compose -f compose.yaml -f compose.test.yaml down
~~~

## 复刻路线

| 阶段 | 亲手实现 | 可以验证的结果 |
|---|---|---|
| 一 | 在 PostgreSQL 中手写转账事务和余额约束 | 在扣款和入账之间报错，确认两边都不变 |
| 二 | 加唯一请求编号和最终回执 | 32 个线程重试同一个编号，只有一条请求记录和两条分录 |
| 三 | 统一加锁顺序，处理余额不足 | 双向转账不会因相反锁顺序形成环，多个请求不能透支 |
| 四 | 加待投递表、租约和消费去重表 | 消费后丢失确认，下一次投递不会重复改变投影 |
| 五 | 用历史检查器独立验收 | 说清楚一个总余额正确但执行顺序不可能的反例 |

入口见 [Ledger.java](../src/main/java/dev/ledgerreplay/Ledger.java)、[Delivery.java](../src/main/java/dev/ledgerreplay/Delivery.java) 和 [LedgerTest.java](../src/test/java/dev/ledgerreplay/LedgerTest.java)。数据库里同时保存业务账本和消费结果，使用独立事务制造故障窗口。这里没有跨机房复制或外部消息队列。项目验证的是重试后本地效果不重复，不能据此声称所有外部操作都恰好执行一次。

代码和文档由 OpenAI Codex 辅助开发。实际复刻时建议自己先写出失败用例，保留亲自定位和修复问题的记录。
