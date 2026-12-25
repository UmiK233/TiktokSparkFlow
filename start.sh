#!/bin/bash

set -e

export DISPLAY=:99

echo "Starting Xvfb on ${DISPLAY}..."

# 容器意外退出后可能遗留 X11 锁文件；本容器独占 :99，可安全清理后重建。
rm -f /tmp/.X99-lock /tmp/.X11-unix/X99
Xvfb :99 -screen 0 1600x1000x24 -nolisten tcp &
xvfb_pid=$!

# Xvfb 在后台启动失败时，不能继续启动 Java，否则有头 Chromium 会在稍后才报错。
for _ in $(seq 1 50); do
  if ! kill -0 "$xvfb_pid" 2>/dev/null; then
    wait "$xvfb_pid"
    echo "Xvfb failed to start" >&2
    exit 1
  fi
  if [ -S /tmp/.X11-unix/X99 ]; then
    break
  fi
  sleep 0.1
done

if [ ! -S /tmp/.X11-unix/X99 ]; then
  echo "Xvfb did not create the X11 socket in time" >&2
  exit 1
fi

echo "Starting x11vnc..."

x11vnc -display "${DISPLAY}" -forever -shared &

echo "Starting noVNC..."
websockify --web /usr/share/novnc 6080 localhost:5900 &

echo "Starting Spring Boot..."

exec java -jar /TiktokSparkFlow/app.jar
