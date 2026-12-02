#!/usr/bin/env bash
#
# 官方文档: https://docs.docker.com/desktop/setup/install/linux/ubuntu/
#         https://docs.docker.com/engine/install/ubuntu/
#
# 说明:
#   本机已通过 snap 安装 Docker Engine 29.x（dockerd active，docker compose v2 可用）。
#   服务器/无 GUI 环境使用 Docker Engine 即可，无需 Docker Desktop。
#   Docker Desktop 是带 GUI 的桌面产品（依赖 KVM/QEMU），如确需安装见文末说明。
#
# 本脚本: 按官方仓库方式安装 Docker Engine + compose 插件（apt 版，与 snap 版二选一）
set -euo pipefail

# 1. 卸载冲突的旧包（snap 版如需保留可跳过 apt-get purge 这一行）
for pkg in docker.io docker-doc docker-compose docker-compose-v2 podman-docker containerd runc; do
  sudo apt-get remove -y "$pkg" 2>/dev/null || true
done

# 2. 添加 Docker 官方 GPG key 与 apt 源（Ubuntu 26.04 codename=resolute，官方源已支持）
sudo apt-get update
sudo apt-get install -y ca-certificates curl gnupg
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc

# shellcheck disable=SC1091
. /etc/os-release
echo \
  "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] \
https://download.docker.com/linux/ubuntu ${VERSION_CODENAME} stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null

# 3. 安装 Engine / containerd / buildx / compose 插件
sudo apt-get update
sudo apt-get install -y docker-ce docker-ce-cli containerd.io \
  docker-buildx-plugin docker-compose-plugin

# 4. 免 sudo 使用 docker
sudo usermod -aG docker "$USER"
echo ">> 重新登录或执行 'newgrp docker' 后生效"

sudo systemctl enable --now docker
docker version

# ---------------------------------------------------------------------------
# Docker Desktop（可选，仅桌面 GUI 场景）官方安装步骤:
#   # 前置: KVM 可用 (ls /dev/kvm)，Ubuntu 22.04+，amd64
#   sudo apt-get install -y gnome-terminal qemu-system-x86
#   # 下载: https://docs.docker.com/desktop/setup/install/linux/ubuntu/
#   sudo apt-get install -y ./docker-desktop-amd64.deb
#   systemctl --user start docker-desktop      # 或从应用菜单启动
# 注意: Desktop 与本机已有的 Engine 会切换 context，二者不要同时管理同一 daemon。
# ---------------------------------------------------------------------------
