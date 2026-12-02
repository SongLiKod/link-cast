@echo off
echo 正在启动 Server 和 Web 开发服务...

:: 启动 dev:server，在新的 cmd 窗口中运行并保持窗口打开
start cmd /k "npm run dev:server"

:: 启动 dev:web，在新的 cmd 窗口中运行并保持窗口打开
start cmd /k "npm run dev:web"

echo 启动命令已发送！