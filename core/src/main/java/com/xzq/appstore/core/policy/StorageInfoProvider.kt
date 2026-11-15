package com.xzq.appstore.core.policy

/** 提供设备存储空间信息，用于策略中心判断下载/安装前置条件。 */
interface StorageInfoProvider {
    /** 返回当前可用于写入的字节数。 */
    fun usableSpaceBytes(): Long
}
