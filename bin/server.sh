#!/usr/bin/env bash
# Linux 端：./server.sh start|stop|restart|status|logs
# 读取 $RELAY_HOME/server.yml、$RELAY_HOME/server.env（RELAY_HOME 默认为本目录的上一级）
exec "$(cd "$(dirname "$0")" && pwd)/relayctl.sh" server "${1:-}"
