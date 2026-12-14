# 隔离部署与回滚

## 正式服务的单目录部署

生产安装位于服务器的 `~/new-rc/`。在该目录运行 `./status.sh`、`./start.sh`、`./stop.sh` 或 `sudo ./configure.sh`。程序、网页、STUN 运行库、配置、证书、授权数据库以及实际的 nginx/systemd 配置均在此目录。主机的 nginx 站点直接 include 服务目录中的 `nginx/new-rc.conf`，systemd 通过符号链接加载单元。远控运行路径为 HTTPS `/new_rc/`，浏览器登录 Cookie 有效期为 365 天，设备继续使用原有 HTTPS 根地址。[运维与迁移说明](home/README.md)

搬迁已有安装时复制完整生产目录。由源码组装新包时，把 [配置与启停脚本](home/) 放在包顶层，协调程序放到 `bin/signaling`，将[证书续期工具](new-rc-renew/)编译为 `bin/new-rc-renew`，网页放在 `web/`，coturn 及匹配的 Linux 动态库按原软件包布局放在 `stun/usr/`。将 [systemd 模板](systemd/) 放到 `templates/systemd/`，[nginx 模板](nginx/new-rc.conf.template) 放到 `templates/nginx/`。模板中的路径和地址由配置脚本根据实际安装目录生成。首次配置用 `sudo ./configure.sh --ip 公网IPv4`。

## 0.4.0 自动化升级

备份现有 SQLite 和配置，更新协调程序、整个 web 目录以及 [nginx 模板](nginx/new-rc.conf.template)，按本部署方式生成配置并验证后再升级手机。设备端增加 HTTPS 根路径 `POST /api/device/automation/sync`，携带设备令牌，正文上限 640 KiB。浏览器的 `api/automation`、命令和图片沿用登录入口及逐设备配对授权，勿将它们加入免登录设备路由。

协调程序启动时增量建表。数据库会保存自动化记录和模块主动提交的图片，按敏感数据保护数据库、WAL 及备份。在线查询仅返回 72 小时内的有效报告。回滚前先在手机上关闭自动化，再恢复匹配的服务、网页和代理配置。旧服务不会清理新增表，历史备份的留存需独立管理。[上限与测试步骤](../docs/AUTOMATION.md)

## 只有公网 TCP 443 时

独立运行 Linux 协调程序时，可以由同一个进程在 TCP 443 上提供 HTTPS、WSS 和 TURN/TLS。设置 `RC_LISTEN=0.0.0.0:443`、实际的 `RC_ORIGIN=https://你的域名`、`RC_TLS_CERT`、`RC_TLS_KEY`、`RC_WEB` 和 `RC_DATABASE`。将 `RC_SHARED_TURN_IP` 设为该实例的 IPv4 地址，在本机私密配置中为 `RC_TURN_SECRET` 生成至少 32 字节的独立随机密钥，清空 `RC_TURN_URLS`。进程需具备绑定 443 的权限，证书须对访问用的域名或 IP 有效。此方式适用于有独立空闲 443 端口的实例。

服务按会话签发中继凭据，浏览器和手机都经 TLS 连入同一个实例。中继只在该进程的虚拟网络内转发两个端点的媒体和控制包。内部分配端口无需在安全组中开放。HTTPS、信令和中继共用 460,000 字节/秒的应用出口额度，IP 包头与重传不计入该数值。常规 coturn 多端口部署仍见下文。

### 公网直连的 STUN 配置

`RC_STUN_URLS` 向两端提供直连阶段使用的 STUN 地址。手机和浏览器位于不同 NAT 后面时，可设置双方均可访问的 UDP STUN 服务收集映射候选。只启用 TCP 443 上的 TURN/TLS 时，公网中继可以工作；直连阶段仍取决于端点本身的可达性及所配置的 STUN。设置后应在两个独立接入网上复测，按实际选中的候选对判定结果。

## 无 Docker 回环测试

部署前请在目标 Linux 主机上核对容器运行时、cgroup 版本及网络整形权限。

在具备常规 Ubuntu 命令的 Linux x86_64 主机上，从已获准使用且可写的独立工程目录运行随附二进制。脚本不下载依赖，本轮临时联调仅使用回环端口，无需 Docker 或 sudo。

```sh
bash deploy/loopback-test.sh 18787
```

脚本先检查监听冲突，在工程目录下创建唯一的 0700 临时目录，复制协调程序，只从本项目 web 目录提供静态内容，并创建全新的 SQLite。启动后核对监听者 PID，只打印临时路径。保持该终端前台运行，在同一主机访问打印的 HTTP 回环地址；按 Ctrl+C、收到 TERM/HUP 或子进程退出会清理本次文件并再次检查端口。突发掉电、SIGKILL 等无法执行退出清理的情况，应保留日志与目录，按记录核准进程及文件归属后清理。原有服务仍按测试前的基线单独复核。[启动与清理脚本](loopback-test.sh)

此回环方式用于网页、注册和信令联调，默认禁用 TURN，也不向现有网卡添加任何整形规则。手机正式客户端要求可信的 HTTPS；局部回环测试不覆盖它的公网链路。普通进程的运行没有建立项目公网 4 Mbps 或服务组 500 MB 硬限制，无容器正式部署需另行落实下面的资源隔离措施。

## 正式部署的两种方案

| 方案 | 经批准的准备与验收 |
|---|---|
| 预建项目镜像和容器运行时 | 在开发环境构建、核对镜像摘要。确认现有获准运行时，或单独审批后准备兼容 Docker/Compose。使用独立 bridge 和容器 cgroup，将协调服务及 coturn 合计纳入 500,000,000 字节上限；在项目 veth 对全部服务出口整形为 4 Mbps。按下文验证证书、监听、资源计数、原有业务和回滚。 |
| 专用网络命名空间、资源组与本地 coturn | 由运维单独批准并准备项目专属 network namespace、veth、受委派 cgroup v2 组、获准的项目级 coturn 二进制及依赖。把协调服务、静态网页及 coturn 都置于该命名空间和 cgroup，设置 `memory.max=500000000` 和相应 swap 约束；仅在项目 veth 设置同一 4 Mbps 出口整形。准备 TLS、监听和获准的 UDP 转发范围，验证实际公网流量经过该 veth，核查 `memory.peak` 与 `tc -s`。本工程回环脚本不会创建这些特权资源；预检、备份、审批和回滚完成前不启用公网。 |

## 容器模板

容器模板要求 Linux、已有 Docker Compose、cgroup v2 和独立 Docker bridge。所有服务在同一个容器资源组运行。默认端口只映射到主机 127.0.0.1，部署前应确认 Docker Engine ≥ 28，避免旧版 Docker 对 localhost 发布端口的同网段可达问题。没有获批的公网入口时，在本机完成联调。这里的命令不会自动调整宿主机代理、防火墙或启动项。运行 Docker 会正常创建项目自己的网络、端口映射、镜像、容器和数据卷，须纳入变更记录。

## 本地部署配置

在 `deploy/` 下从 `.env.example` 复制出 `.env`，按部署环境设置 HTTPS 访问地址、TURN 公网地址及凭据目录。Docker Compose 在该目录运行时自动读取 `.env`。证书、私钥和 TURN 密钥放在本机私密目录中。

## 本机启动

在工程的 deploy 目录执行，先查同名 Compose 项目、卷、镜像、各端口占用，确认不存在冲突。构建请在开发机完成；生产使用预先构建、核验摘要的镜像并单独审批。Dockerfile 的专用构建上下文清单只包含三端中的服务与网页源码及必要模板。

```sh
export RC_SECRET_DIR="$PWD/private-rtc"
sh make-secrets.sh "$RC_SECRET_DIR"
docker compose config --quiet
docker compose up -d --build
docker compose ps
```

打开 http://127.0.0.1:8787 。初始配置没有公网 ICE URL。手机使用本机生成的 32 字节随机安装密钥自动登记。默认只生成服务器内部的 turn 文件，供协调服务与 coturn 签发临时凭据。保留旧版本的 enrollment 文件或显式设置 RC_ENROLLMENT_TOKEN 时，原登记接口继续接受旧客户端；升级前已配对的浏览器及已有设备凭据继续有效。只在受信任设备间传输数据库与私密文件。单独运行协调程序可从 server 目录执行 go run .，回环环境无需登记口令，默认只监听 127.0.0.1:8787。

## 登记、配对与容量

自动登记请求为 POST /api/device/enroll，正文含 name、installationKey。相同安装密钥在同一数据库重试，返回相同 deviceId 和 deviceToken。对于设备登记，SQLite 保存设备令牌摘要及授权状态，安装密钥只在请求处理期间使用。当前项目支持 1,024 个自动登记和 128 个从未配对的待授权设备。首次登记只获得本设备身份，浏览器需持有设备显示的 8 位一次性数字码，才能看到并连接该设备。码有效 2 分钟，可按四位分组输入，使用后失效。全局最多同时发放 32 个有效码，每设备最多 32 个浏览器授权。浏览器授权、在线被控端和活动会话三者齐备后，才可按协议申请中继。

自动登记和浏览器兑换配对码两个入口各限单来源 IP 每分钟 8 次、全服务每分钟 40 次，超限返回 429。已配对关系超过 30 天需重新配对。后台每小时、启动时和产生新登记时回收过期状态；从未配对的安装连续闲置 24 小时会清理，曾配对的安装在无有效授权且闲置 90 天后清理。再次使用原安装密钥可以恢复同一个设备身份。旧系统的设备记录不纳入该清理。反向代理后的限流使用当前 TCP 对端地址；本模板直接终止 TLS。开放自助登记时，访客也可以登记并配对自己持有的设备；中继的单会话与带宽配额仍需监测。

## 正式接入前的准备

1. 记录项目外现有业务的响应、端口、可用内存、网络流量和测试窗口。准备获准使用的域名、有效证书和公网地址。核实公网带宽按 6 Mbps 估算、项目可用 4 Mbps，确认是否有每月流量额度。新公网端口、云安全组、域名或已有代理调整须单独批准。
2. 在私密目录提供有效的 fullchain.pem 和 privkey.pem。设置 RC_ENABLE_TLS=1、RC_PUBLISH_IP 为获准绑定的本机地址、RC_ORIGIN 为访问网页的准确 HTTPS 源（含端口）、RC_TURN_REALM 为专用域名、RC_TURN_PUBLIC_IP 为被云 NAT 映射的实际公网 IPv4。容器内由程序直接终止 HTTPS/WSS，保证流量经过同一容器整形。网页和 TURN/TLS 可以使用同一主机名的证书。配置 RC_STUN_URLS=stun:该域名:3478；RC_TURN_URLS 为逗号分隔的 turn:该域名:3478?transport=udp、turn:该域名:3478?transport=tcp、turns:该域名:5349?transport=tcp。
3. 申请、验证 HTTPS/WSS TCP 8787、STUN/TURN TCP 和 UDP 3478、TURN/TLS TCP 5349，以及 UDP 49170–49181 转发范围的逐端口等号映射。模板不会占用或改造现有 443。只允许 TCP 443 的受限网络需另行规划专用公网 IP 与获批的 443 入口，否则明确记为不覆盖。端点之间的公网 IPv6 host 直连可由 ICE 正常检查，而这套 coturn 模板的中继监听为 IPv4。
4. 在更新或移除之前由运维保存容器镜像摘要、Compose 配置（不含密钥）、端口映射、SQLite 与数据卷的一致性备份。停止本项目实例后再复制数据库，原有服务照常运行。升级应用时挂回原项目数据卷。私钥换新或轮换 TURN 密钥需要协调两个进程同步重启；由手机上的“撤销”立即终止当前控制并删除浏览器授权。已签发 TURN 临时凭据最多一小时有效，已有 TURN 分配按服务器刷新／过期机制回收；这和 WebRTC 端点立即停止处理控制是两项不同的验证。

## 现场核验

```sh
docker compose exec -T rtc cat /sys/fs/cgroup/memory.max
docker compose exec -T rtc cat /sys/fs/cgroup/memory.peak
docker compose exec -T rtc tc -s qdisc show dev eth0
docker compose exec -T rtc cat /sys/class/net/eth0/statistics/tx_bytes
docker compose ps
```

容器启动时只有在自身 veth 上成功建立 4,000,000 bit/s 的 token bucket 后才启动两个进程。16 KB 令牌桶允许短时突发，4 Mbps 是持续总出口上限。计入同一 veth 上的 Web、信令、TURN、协议头与重传。云厂商外层封装需与运营商计费计数核对。内存硬上限 500,000,000 字节覆盖整个容器，生产不做压测。CPU、进程数、临时文件系统和日志轮转各有边界。观察入站、出站、CPU、内存、丢包及原有业务可用性；不得把主机所有业务的总计数当作远控的计数。媒体质量和文件数据流由端点根据是否选中了 relay 候选来限制。

单设备只能同时有一位主控，服务实例只允许一个中继控制会话。TURN 层允许该会话的两个端点和不同传输产生多个 allocations，因此 allocation 配额与会话数分别配置。TURN 配置的 max-bps 和 bps-capacity 单位为字节/秒，入站和出站分别计算；最终出口约束在共享 veth。若链路不具备公网或服务额度已满，控制网页应显示错误。

## 回滚

记录项目创建的容器标识、数据卷、镜像摘要和端口；执行 docker compose down 只停止并删除本项目容器及网络。正常回滚保留该项目的数据卷和私密目录。确认无活动进程、监听或转发端口，容器网络整形规则随网络命名空间一起移除。逐项比较原有业务的健康检查、端口和基线，不覆盖测试期间其他业务产生的修改。卸载时在明确批准并确认备份可恢复后，再按精确卷名移除仅属于本项目的数据。不要使用宿主机级清理命令。若无法确认恢复，停止后续变更并报告差异。公网入口和域名等持久变更按各自事先批准的回滚方案处理。
