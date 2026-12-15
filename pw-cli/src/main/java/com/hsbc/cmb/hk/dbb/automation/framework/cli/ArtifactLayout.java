package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 生成产物的落点与包名（<b>由配置决定</b>，不再固定写 {@code target/}）。
 *
 * <h2>为什么不能落在 target</h2>
 * <p>生成物是业务工程里的<b>用例与源码</b>：要能编译、能 review、能提交。{@code target/} 是 Maven 的构建
 * 产物目录，而 {@code pw run} 只在用例工程里跑 {@code mvn test} —— 落在 target 的脚本根本不在编译路径上，
 * 只能靠人手拷，"生成完就能跑"这条闭环其实是断的。证据类产物（mvn.log / summary.json / run.json / 截图）
 * 仍留 {@code tmp/pw-run/<runId>/}：那是运行痕迹，本来就不该进仓库（{@code tmp/} 已 gitignore）。</p>
 *
 * <h2>布局</h2>
 * <pre>
 *   &lt;feature.base&gt;/&lt;function&gt;.&lt;version&gt;.feature      一份功能需求一个文件，版本即文件名的一部分
 *   &lt;glue.base&gt;/&lt;function&gt;/glue/&lt;Function&gt;Glue.java
 *   &lt;steps.base&gt;/&lt;function&gt;/steps/&lt;Function&gt;Steps.java
 *   &lt;pages.base&gt;/&lt;function&gt;/page/&lt;Function&gt;Page.java
 * </pre>
 * 全部 base 来自 {@code pw.artifacts.*}（见 {@link ConfigRegistry}），具体路径 =
 * {@code base + function + 角色目录}，与你描述的「base 路径 + functionName + role」一致。
 *
 * <h2>包名从目录推导</h2>
 * <p>Java 的包名与目录必须同构，不同构时 javac 直接报错，而这类错误在"文件已经生成出来"时最难看出来。
 * 因此包名不是拼出来的，而是把目标目录相对 {@code pw.artifacts.java.root} 归一成点分形式；目标目录不在
 * 源码根之下就<b>拒绝生成</b>，并说明该改哪个键。</p>
 *
 * <h2>function / version 的字符集</h2>
 * <p>两者都会进入路径与 Java 标识符，所以按白名单校验：{@code function} 必须是合法包段
 * （小写字母开头，仅小写字母/数字/下划线），{@code version} 必须是 {@code v + 数字}。这样既保证能编译，
 * 也顺带挡掉 {@code ../} 之类的路径穿越。</p>
 */
record ArtifactLayout(Path root, String requirementsRoot, Path featureBase, Path javaRoot,
                      Path glueBase, Path stepsBase, Path pageBase) {

    /** 功能目录下的角色子目录名（约定的一部分，不单独配置：base 才是配置项）。 */
    static final String GLUE_DIR = "glue";
    static final String STEPS_DIR = "steps";
    static final String PAGE_DIR = "page";

    /** 接口案例表目录（功能目录下，与版本目录平级）：{@code requirements/<function>/api}。 */
    static final String API_DIR = "api";

    /** 默认版本：需求树里没有指定 {@code --version} 时取它，与 {@code requirements/<function>/v1} 对应。 */
    static final String DEFAULT_VERSION = "v1";

    private static final Pattern FUNCTION = Pattern.compile("[a-z][a-z0-9_]*");
    private static final Pattern VERSION = Pattern.compile("v[0-9]+");

    /** 生成产物的四份文件与三个包名（一次算齐，避免调用方各自拼路径）。 */
    record Targets(String function, String version, String area,
                   Path featureFile, Path glueFile, Path stepsFile, Path pageFile,
                   String gluePackage, String stepsPackage, String pagePackage,
                   String glueClassName, String stepsClassName, String pageClassName) {

        /** Gherkin 里的 Feature 标题；与文件名（含版本）刻意分开：标题是功能名，版本在文件与标签上。 */
        String featureName() {
            return function;
        }

        /** impact 报告与归档的根名：同名的功能落在不同分区时必须各有一份，不能互相覆盖。 */
        String impactKey() {
            return (area == null || area.isBlank() ? "" : area + ".") + function + "." + version;
        }
    }

    /** 按用例工程内的配置推导（系统属性 &gt; 工程内 pw.conf/pw.properties &gt; 进程配置 &gt; 默认值）。 */
    static ArtifactLayout fromConfig(Path projectRoot) {
        Path absRoot = projectRoot.toAbsolutePath().normalize();
        ProjectConfig config = ProjectConfig.read(absRoot);
        return new ArtifactLayout(
                absRoot,
                config.get(ConfigRegistry.PW_REQUIREMENTS_ROOT),
                resolve(absRoot, config, ConfigRegistry.PW_ARTIFACTS_FEATURE_BASE),
                resolve(absRoot, config, ConfigRegistry.PW_ARTIFACTS_JAVA_ROOT),
                resolve(absRoot, config, ConfigRegistry.PW_ARTIFACTS_GLUE_BASE),
                resolve(absRoot, config, ConfigRegistry.PW_ARTIFACTS_STEPS_BASE),
                resolve(absRoot, config, ConfigRegistry.PW_ARTIFACTS_PAGES_BASE));
    }

    /**
     * 以某个 Java 包为基（{@code pw init} 用）：角色 base 取 {@code <java.root>/<package 路径>/function}，
     * feature base 仍走配置，保证「init 生成的骨架」与「gen 落的位置」是同一套规则。
     *
     * <p>这里用<b>默认值</b>而不是工程配置：init 是"从零建一个工程"，此刻还没有工程配置可读，
     * 而生成的 {@code pw.conf} 会把同一组值固化下来。若 init 读的是调用者所在目录的配置，
     * 骨架就会落在别人的路径上——那是不可预期的写入。</p>
     */
    static ArtifactLayout forPackage(Path root, String packageName) {
        Path absRoot = root.toAbsolutePath().normalize();
        Path javaRoot = absRoot.resolve(ConfigRegistry.PW_ARTIFACTS_JAVA_ROOT.defaultValue()).normalize();
        Path functionBase = javaRoot.resolve(packageName.replace('.', '/')).resolve("function");
        Path featureBase = absRoot.resolve(ConfigRegistry.PW_ARTIFACTS_FEATURE_BASE.defaultValue()).normalize();
        return new ArtifactLayout(absRoot, ConfigRegistry.PW_REQUIREMENTS_ROOT.defaultValue(),
                featureBase, javaRoot, functionBase, functionBase, functionBase);
    }

    /**
     * 推导一次生成的全部落点。
     *
     * @throws IllegalArgumentException function/version 不合法，或某个 base 不在 java.root 之下（包名无法推导）
     */
    Targets targets(String function, String version) {
        return targets(function, version, null);
    }

    /**
     * 推导一次生成的全部落点，可带一个<b>功能分区</b>（{@code pre_logon} / {@code logon} / {@code homepage} / 任一功能名）。
     *
     * <p>分区只做两件事：把产物按业务模块收进一层目录，并给类名加前缀。两者都为了让人找得到——
     * 同样是按功能分目录，多一层分区之后，从包名就能看出这个功能属于登录前、登录还是首页。</p>
     *
     * <p>类名不重复叠加：{@code --area logon --function logon_username_validation} 得到
     * {@code LogonUsernameValidationGlue}，而不是 {@code LogonLogon...}。</p>
     *
     * @throws IllegalArgumentException function/version/area 不合法，或某个 base 不在 java.root 之下（包名无法推导）
     */
    Targets targets(String function, String version, String area) {
        String name = validateFunction(function);
        String ver = validateVersion(version == null || version.isBlank() ? DEFAULT_VERSION : version);
        String group = area == null || area.isBlank() ? null : validateArea(area, name);
        String cls = className(group, name);

        Path glueDir = (group == null ? glueBase : glueBase.resolve(group)).resolve(name).resolve(GLUE_DIR);
        Path stepsDir = (group == null ? stepsBase : stepsBase.resolve(group)).resolve(name).resolve(STEPS_DIR);
        Path pageDir = (group == null ? pageBase : pageBase.resolve(group)).resolve(name).resolve(PAGE_DIR);
        Path featureDir = group == null ? featureBase : featureBase.resolve(group);
        return new Targets(name, ver, group,
                featureDir.resolve(name + "." + ver + ".feature"),
                glueDir.resolve(cls + "Glue.java"),
                stepsDir.resolve(cls + "Steps.java"),
                pageDir.resolve(cls + "Page.java"),
                packageOf(glueDir), packageOf(stepsDir), packageOf(pageDir),
                cls + "Glue", cls + "Steps", cls + "Page");
    }

    /**
     * 功能分区：写 {@code pre-logon} 也接受，规范成 {@code pre_logon}——它会进包名，而连字符不是合法包段。
     */
    static String validateArea(String raw, String function) {
        String area = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT).replace('-', '_');
        if (!FUNCTION.matcher(area).matches()) {
            throw new IllegalArgumentException("area 必须是小写开头的片段（pre-logon / logon / homepage 或某个功能名），实际："
                    + (area.isEmpty() ? "<空>" : raw)
                    + "。它会同时进入目录名与 Java 包名（连字符会规范成下划线）");
        }
        if (area.equals(function)) {
            throw new IllegalArgumentException("area 与 function 相同（" + area + "）：目录与类名会重复一层，去掉 --area 即可");
        }
        return area;
    }

    /** {@code area=logon, function=username_validation} → {@code LogonUsernameValidation}；已带前缀则不叠加。 */
    static String className(String area, String function) {
        String cls = pascal(function);
        if (area == null) {
            return cls;
        }
        String prefix = pascal(area);
        return cls.startsWith(prefix) ? cls : prefix + cls;
    }

    /** {@code requirements/<function>/<version>/requirement.md}。 */
    Path requirementFile(String function, String version) {
        String name = validateFunction(function);
        String ver = validateVersion(version == null || version.isBlank() ? DEFAULT_VERSION : version);
        return root.resolve(requirementsRoot()).resolve(name).resolve(ver).resolve("requirement.md");
    }

    /**
     * {@code requirements/<function>/api}：该功能的接口案例表目录（一接口一份 md）。
     *
     * <p>与版本目录平级：接口案例表描述的是"这个功能牵扯哪些接口、各有哪些输入组合"，
     * 不随需求版本变化——版本变的是需求正文。</p>
     */
    Path apiCaseDir(String function) {
        String name = validateFunction(function);
        return root.resolve(requirementsRoot()).resolve(name).resolve(API_DIR);
    }

    /** 相对工程根的展示路径（台账里写相对路径：换机器后仍然可读）。 */
    String display(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        return abs.startsWith(root) ? root.relativize(abs).toString().replace('\\', '/') : abs.toString();
    }

    static String validateFunction(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (!FUNCTION.matcher(name).matches()) {
            throw new IllegalArgumentException("function 必须是小写字母开头的包段（小写字母/数字/下划线），实际："
                    + (name.isEmpty() ? "<空>" : name)
                    + "。它会同时进入目录名、文件名与 Java 包名，带连字符或大写会导致生成物编译不过");
        }
        return name;
    }

    static String validateVersion(String raw) {
        String version = raw == null ? "" : raw.trim();
        if (!VERSION.matcher(version).matches()) {
            throw new IllegalArgumentException("version 必须是 v + 数字（如 v1、v2），实际："
                    + (version.isEmpty() ? "<空>" : version));
        }
        return version;
    }

    /** {@code payment_transfer} → {@code PaymentTransfer}（类名）。 */
    static String pascal(String function) {
        StringBuilder out = new StringBuilder(function.length());
        boolean upper = true;
        for (char c : function.toCharArray()) {
            if (c == '_') {
                upper = true;
                continue;
            }
            out.append(upper ? Character.toUpperCase(c) : c);
            upper = false;
        }
        return out.toString();
    }

    private String packageOf(Path dir) {
        Path abs = dir.toAbsolutePath().normalize();
        if (!abs.startsWith(javaRoot)) {
            throw new IllegalArgumentException("生成目录 " + display(abs) + " 不在 Java 源码根 "
                    + display(javaRoot) + " 之下，包名无法推导：请把 pw.artifacts.glue/steps/pages.base "
                    + "配到 " + display(javaRoot) + " 之内（目录与包名必须同构，否则编译不过）");
        }
        List<String> segments = new ArrayList<>();
        for (Path part : javaRoot.relativize(abs)) {
            segments.add(part.toString());
        }
        return String.join(".", segments);
    }

    private static Path resolve(Path root, ProjectConfig config, ConfigRegistry key) {
        return root.resolve(config.get(key)).normalize();
    }
}
