# KalaKTV 服务端部署（NAS / Docker）

服务端是可选的。不装它，电视照样能唱本地歌和网盘歌；装了以后，可以把歌放在 NAS 上，电视搜歌时会多出「NAS」这一路来源。

服务端的源码没有公开，这里只提供编译好的镜像和部署文件。镜像目前只有 x86-64（amd64）版本，ARM 芯片的 NAS 用不了。

## 需要什么

- 一台 x86-64 芯片、能跑 Docker 和 Docker Compose 的 NAS 或电脑，和电视在同一个局域网
- 能用 SSH 登录它

## 步骤

1. 建一个目录，把本目录的两个文件下载进去：

   ```sh
   mkdir -p /volume1/docker/kalaktv && cd /volume1/docker/kalaktv
   curl -LO https://raw.githubusercontent.com/riowang88/KalaKTV/main/deploy/docker-compose.yml
   curl -LO https://raw.githubusercontent.com/riowang88/KalaKTV/main/deploy/.env.example
   ```

2. 先把数据目录建出来，这样它们属于你自己的用户：

   ```sh
   mkdir -p data inbox models cookies worker-work openlist-data
   ```

3. 准备 `.env`，填一个随机口令：

   ```sh
   cp .env.example .env
   sed -i "s/^WORKER_TOKEN=.*/WORKER_TOKEN=$(openssl rand -hex 24)/" .env
   ```

4. 群晖等 NAS 上，把 `OPENLIST_USER` 改成你自己的用户编号和组编号，否则 OpenList 对数据目录没有写权限，会反复重启：

   ```sh
   id -u; id -g            # 例如输出 1026 和 100
   sed -i 's/^OPENLIST_USER=.*/OPENLIST_USER=1026:100/' .env
   ```

5. 启动：

   ```sh
   docker compose pull
   docker compose up -d
   docker compose ps                       # server 一行应显示 healthy
   curl -s http://127.0.0.1:8000/health    # 返回 {"ok":true}
   ```

## 常见情况

| 情况 | 处理 |
|---|---|
| `docker compose pull` 报 `EOF`、超时 | 国内网络连 Docker Hub 经常中断。先给 Docker 配镜像加速或代理，再重试 |
| 8000 或 5244 端口已被占用 | 在 `.env` 里改 `SERVER_PORT`、`OPENLIST_PORT`。电视上填的端口跟着改 |
| 8443 端口已被占用 | 改 `docker-compose.yml` 里 `"8443:8443"` 冒号左边的数字 |
| 启动时报 `could not find an available ... address pool` | 在 `.env` 里设 `KTV_SUBNET`，换一个没用过的网段 |
| openlist 容器反复重启 | 见上面第 4 步 |

## 加歌

把视频文件放进 `inbox` 目录，文件名写成 `歌手 - 歌名.mp4`（mkv 等常见格式也可以）。服务端自动入库，处理完后 `inbox` 里的文件会被收走。

原唱和伴奏分别放在两条音轨里的文件直接可用，播放时能切换原伴唱。

## 电视上连接

1. 电视首页右下角选「网盘与 NAS」，再选「NAS 设置服务地址」。
2. 填 `http://NAS的IP:8000`，例如 `http://192.168.1.20:8000`。这是 KalaKTV 服务端的地址，不是 SMB 或 WebDAV 地址。
3. 选「保存」。再打开这个菜单，这一行变成「NAS 修改服务地址」，就是存上了。
4. 到「歌名」里搜索，NAS 上的歌会出现在结果里，来源一栏写着 NAS。

## 注意

- 服务端没有密码，任何能访问这个端口的人都能操作。只在自家局域网里用，不要把端口映射到公网。
- 官方曲库默认关闭，见 `.env.example` 里的说明。
- 镜像名里的 `home-ktv` 是这个项目早期的名字。
