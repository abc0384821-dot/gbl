package com.mclauncher;

/**
 * 一次可用的更新（1.5 起<b>优先来自 Gitee releases</b>，官网 / GitHub 仅作兜底）。
 *
 * <p>{@code url} 为下载主源：1.5 起固定指向 Gitee 直链
 * （{@code 1.0} 的 {@code <版本>-update.zip}），保证校园网（通 Gitee、不通官网/GitHub）也能下到。
 * {@code altUrl} 为备源（{@code github} 字段或原 {@code url}），主源失败时安装器自动换源。
 *
 * <p>{@code sha256} / {@code sizeBytes} 在走 Gitee releases 源时从 release 资产里取；取不到时可能为空 / 0，
 * 安装器据此决定是否做严格校验（有则严校，兜底不强求）。
 */
public record UpdateInfo(String version, String build, String url, String sha256,
                         long sizeBytes, String altUrl) {

    /** 兼容只有主源的构造方式（Gitee latest 兜底、手动拼装等）。 */
    public UpdateInfo(String version, String build, String url, String sha256, long sizeBytes) {
        this(version, build, url, sha256, sizeBytes, null);
    }
}
