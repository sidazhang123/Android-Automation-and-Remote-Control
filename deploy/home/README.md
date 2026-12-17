# 生产远控服务

此目录是生产安装的根目录。在服务器上进入 `~/new-rc` 即可找到程序、网页、设置、配对数据库、证书和管理脚本。

远控网页、信令和 TURN/TLS 共用 TCP 3389。程序保留并发连接保护，系统服务组保留 500,000,000 字节内存上限。端点根据链路状态自动调节视频和文件发送，服务端不设固定带宽上限。公网吞吐仍取决于实例带宽和实际链路。

| 操作 | 命令 |
| --- | --- |
| 查看运行状态、开机自启和下次续期时间 | `./status.sh` |
| 启动协调服务、STUN 和证书续期定时器 | `./start.sh` |
| 停止远控与 STUN，继续为共用 HTTPS 的旧站续证 | `./stop.sh` |
| 搬迁前停止全部项目服务，并等待本轮续期结束 | `./stop.sh --all` |
| 根据当前目录和公网地址重新生成配置、注册启动项 | `sudo ./configure.sh` |
| 查最近的运行日志 | `sudo journalctl -u new-rc -u new-rc-stun -u new-rc-renew -n 80 --no-pager` |

### 去哪里修改

| 工程内位置 | 内容 |
| --- | --- |
| `bin/signaling`、`bin/new-rc-renew` | Go 协调、TURN/TLS 中继和 IP 证书续期程序 |
| `web/` | 正式网页，修改后刷新浏览器即可 |
| `stun/usr/` | 独立 STUN 程序及配套运行库 |
| `config/service.env`、`config/renew.env` | 运行配置、登录校验值、Cookie 签名密钥、中继密钥及公网 IP |
| `data/state.sqlite` | 设备身份与浏览器配对授权 |
| `tls/`、`acme/` | 证书、私钥、ACME 账户与 HTTP-01 验证目录 |
| `templates/` | 修改 nginx 规则或 systemd 参数时编辑这里，再运行配置脚本 |
| `nginx/`、`systemd/` | 配置脚本生成的实际配置文件。nginx 站点通过绝对路径直接 include `nginx/new-rc.conf`，systemd 通过符号链接加载单元 |
| `run/device/` | nginx 向协调服务转发设备请求的 Unix socket，启动服务时创建 |
| `archive/` | 之前的测试资料和历史备份，限管理员读取 |

修改服务环境或程序后，运行 `./stop.sh`、`./start.sh` 使其重新加载。重新配置会按当前安装路径和公网 IP 生成监听地址与文件路径，并保留已有密码校验值、签名密钥和配对数据库。项目使用主机已有的 nginx；启停远控时 nginx 继续提供旧业务。

### 搬到另一台服务器

1. 在原机运行 `./stop.sh --all`。以管理员身份完整复制本目录并保留文件权限、符号链接；跳过 `run/` 中的临时文件。备份含登录凭据与私钥，应存放在私有位置。若需要原机继续运行，复制完后执行 `./start.sh`。
2. 在目标 Ubuntu 主机准备 systemd、nginx、Python 3、libacl 和 OpenSSL。安装路径应在系统启动时即可挂载的本地文件系统（当前部署的 home 与根目录同盘）。放行 TCP 80、443、3389 和 UDP 3478。TCP 80 供旧站和证书验证，443 提供旧站及远控跳转，3389 由远控程序提供 HTTPS/WSS 和 TURN/TLS。
3. 在复制后的目录运行 `sudo ./configure.sh`，随后执行 `./start.sh`、`./status.sh`。公网 IPv4 改变时使用 `sudo ./configure.sh --ip 新公网IPv4`。如目标业务站点不是默认 nginx 站点，可用 `--nginx-site /etc/nginx/sites-enabled/站点文件` 指定。脚本会为服务注册开机自启，创建套接字目录，并校验 nginx 配置。
4. 用浏览器访问新机的 `https://公网IP/new_rc`。公网 IP 改变属于客户端入口变更；原浏览器的登录 Cookie 与手机保存的服务地址仍属于旧主机，需另行处理。用同一 IP 原地迁移不改变入口。

若完全退役原机，确认新机接管证书续期和服务后再取消原机的开机自启。`stop.sh --all` 只停止当前运行，保留启动项。
