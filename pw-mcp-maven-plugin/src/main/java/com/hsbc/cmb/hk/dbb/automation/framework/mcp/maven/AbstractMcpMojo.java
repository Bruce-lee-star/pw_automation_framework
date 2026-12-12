package com.hsbc.cmb.hk.dbb.automation.framework.mcp.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.repository.ArtifactRepository;
import org.apache.maven.artifact.resolver.ArtifactResolutionRequest;
import org.apache.maven.artifact.resolver.ArtifactResolutionResult;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.apache.maven.repository.RepositorySystem;

import java.nio.file.Path;
import java.util.List;

/** Maven goal 的公共部分：解析版本化 MCP 分发包。 */
public abstract class AbstractMcpMojo extends AbstractMojo {

    /** 由 Maven 注入的当前业务项目。 */
    protected MavenProject project;

    /** 由 Maven 注入的本地仓库。 */
    protected ArtifactRepository localRepository;

    /** 由 Maven 注入的远端仓库列表。 */
    protected List<ArtifactRepository> remoteRepositories;

    /** Maven 是否处于离线模式。 */
    protected boolean offline;

    /** 是否强制更新快照/元数据。 */
    protected boolean forceUpdate;

    /** 分发包 groupId。 */
    protected String distGroupId = "com.hsbc.cmb.dbb.hk.automation";

    /** 分发包 artifactId。 */
    protected String distArtifactId = "pw-cli";

    /** 分发包 classifier。 */
    protected String distClassifier = "dist";

    /** 分发包类型。 */
    protected String distType = "zip";

    /** 需要安装的 MCP 版本；为空时使用插件版本。 */
    protected String mcpVersion;

    /** 插件自身版本，由 Maven 注入。 */
    protected String pluginVersion;

    /** Maven 组件：制品解析。 */
    protected RepositorySystem repositorySystem;

    /** 业务仓库根目录。 */
    protected Path projectRoot() {
        return project.getBasedir().toPath().toAbsolutePath().normalize();
    }

    /** 本次使用的 MCP 版本。 */
    protected String resolvedVersion() {
        return mcpVersion == null || mcpVersion.isBlank()
                ? pluginVersion.trim() : mcpVersion.trim();
    }

    /** 从 Maven 仓库解析分发 ZIP。 */
    protected Path resolveDistribution() throws MojoExecutionException {
        String version = resolvedVersion();
        if (version == null || version.isBlank()) {
            throw new MojoExecutionException("cannot resolve the MCP version; configure <mcpVersion> or -Dpw.mcp.version");
        }
        Artifact artifact = repositorySystem.createArtifactWithClassifier(
                distGroupId, distArtifactId, version, distType, distClassifier);
        ArtifactResolutionRequest request = new ArtifactResolutionRequest()
                .setArtifact(artifact)
                .setLocalRepository(localRepository)
                .setRemoteRepositories(remoteRepositories)
                .setResolveTransitively(false)
                .setOffline(offline)
                .setForceUpdate(forceUpdate);
        ArtifactResolutionResult result = repositorySystem.resolve(request);
        if (!result.isSuccess() || artifact.getFile() == null || !artifact.getFile().isFile()) {
            throw new MojoExecutionException("cannot resolve the MCP distribution from Maven:"
                    + distGroupId + ":" + distArtifactId + ":" + version
                    + ":" + distClassifier + "@" + distType
                    + (result.hasMissingArtifacts() ? ", missing=" + result.getMissingArtifacts() : ""));
        }
        getLog().info("MCP distribution: " + artifact.getFile());
        return artifact.getFile().toPath();
    }
}
