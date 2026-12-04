package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 路径可用性探测（只读，不创建任何目录）。
 *
 * <p>{@code doctor} 与 {@code setup} 都要回答"这个审计路径能不能写"：两处各写一份判断，
 * 迟早出现"预检通过、首次写入却失败"的分叉，因此判定只保留这一份。</p>
 */
final class PathProbe {

    private PathProbe() {
    }

    /**
     * 审计文件是否可写。
     *
     * @return {@code {问题, 提示}}：问题非空表示阻塞；提示非空表示"目录尚不存在但首次运行会创建"
     */
    static String[] auditWritability(Path auditFile) {
        Path parent = auditFile.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            return new String[]{"审计文件路径缺少父目录：" + auditFile, null};
        }
        Path existing = parent;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return new String[]{"审计目录不存在且无法推断可写性：" + parent, null};
        }
        if (!Files.isWritable(existing)) {
            return new String[]{"审计目录不可写：" + existing, null};
        }
        return new String[]{null, Files.exists(parent) ? null : "审计目录尚不存在，首次运行桥时创建：" + parent};
    }
}
