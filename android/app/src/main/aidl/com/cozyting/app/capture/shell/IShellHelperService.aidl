package com.cozyting.app.capture.shell;

/**
 * Shizuku UserService 接口：仅负责在 Shizuku 特权进程（uid=2000 或 uid=0）内
 * 将内置音频采集 Helper 连回主 App 的 127.0.0.1 随机端口（带 256-bit 一次性 Token 校验）。
 */
interface IShellHelperService {
    void startHelper(int ctlPort, int pcmPort, String tokenHex);
    int getUid();
    void destroy();
}
