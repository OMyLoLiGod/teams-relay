#!/usr/bin/env bash
# Mac 端：./agent.sh start|stop|restart|status|logs
# 读取 $RELAY_HOME/agent.yml、$RELAY_HOME/agent.env（RELAY_HOME 默认为本目录的上一级）
exec "$(cd "$(dirname "$0")" && pwd)/relayctl.sh" agent "${1:-}"
