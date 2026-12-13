package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import java.io.File

/** Apply the selected sources inside the guest, including environments created by older Eta versions. */
internal object LinuxMirrorSession {
    fun startup(rootfsPath: String, enabled: Boolean = LinuxEnvironmentSettingsRepository.mainlandMirrors.value): String {
        val sources: String
        val sourcesPath: String
        val helper: String
        val helperBody: String
        if (File(rootfsPath).parentFile?.name == "alpine") {
            val mirrors = AlpineEnvironmentInstaller.apkMirrors(enabled)
            val mirror = mirrors.first()
            sources = "$mirror/v3.24/main\n$mirror/v3.24/community"
            sourcesPath = "/etc/apk/repositories"
            helper = "/usr/local/bin/eta-apk"
            helperBody = AlpineEnvironmentInstaller.apkMirrorScript(mirrors)
        } else {
            val mirrors = DebianEnvironmentInstaller.aptMirrors(enabled)
            val mirror = mirrors.first()
            sources = "deb ${mirror.archiveBaseUrl} trixie main\ndeb ${mirror.archiveBaseUrl} trixie-updates main\ndeb ${mirror.securityBaseUrl} trixie-security main"
            sourcesPath = "/etc/apt/sources.list"
            helper = "/usr/local/bin/eta-apt"
            helperBody = DebianEnvironmentInstaller.aptMirrorScript(mirrors)
        }
        val revision = if (enabled) "1-cn" else "1-official"
        val exports = if (enabled) """
            export PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple
            export UV_DEFAULT_INDEX="${'$'}PIP_INDEX_URL"
            export UV_PYTHON_INSTALL_MIRROR=https://registry.npmmirror.com/-/binary/python-build-standalone
            export npm_config_registry=https://registry.npmmirror.com
        """.trimIndent() else ""
        return """
            set -e
            if [ "${'$'}(cat /.eta-download-sources 2>/dev/null)" != $revision ]; then
              printf '%s\n' ${shellQuote(sources)} > $sourcesPath.${'$'}${'$'}
              mv -f $sourcesPath.${'$'}${'$'} $sourcesPath
              printf '%s\n' ${shellQuote(helperBody)} > $helper.${'$'}${'$'}
              chmod 0755 $helper.${'$'}${'$'}
              mv -f $helper.${'$'}${'$'} $helper
              echo $revision > /.eta-download-sources
            fi
            $exports
            exec /bin/sh "${'$'}@"
        """.trimIndent()
    }
}
