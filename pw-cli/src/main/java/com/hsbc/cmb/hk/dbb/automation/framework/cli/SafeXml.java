package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;

/**
 * 构件的 XML 解析入口（surefire 报告、jacoco 报告共用一份硬化配置）。
 *
 * <p>这些文件都来自构建产物，属于"可被替换的输入"：<b>不加载外部 DTD、不展开实体</b>，
 * 避免把"读报告"变成新的攻击面。默认的 {@link ErrorHandler} 会把解析错误直接打到 stderr，
 * 看起来像本命令崩了，因此这里统一改成抛异常，由调用方决定怎么报告。</p>
 *
 * <p><b>为什么允许 DOCTYPE（2026-12-04 实测修复，勿改回 disallow-doctype-decl）</b>：
 * 真实的 jacoco 报告<b>自带</b> {@code <!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">}，
 * 一律禁止 DOCTYPE 会让覆盖率阶段对<b>每一份</b>正常报告都报"不是合法 XML"——
 * 防注入防到把正常输入也拒了，门禁等于恒红。安全边界应落在「不取外部 DTD、不展开实体」：
 * {@code load-external-dtd=false} + {@code external-*-entities=false} + 空 {@link org.xml.sax.EntityResolver}，
 * 三重保证 DTD/实体<b>只被声明、从不被解析或取回</b>。</p>
 */
final class SafeXml {

    private SafeXml() {
    }

    static DocumentBuilder newBuilder() throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            //  安全处理（统一实体上限、不解析也不校验外部 DTD 语义）
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            //  注意：此处刻意<b>不</b>设 disallow-doctype-decl=true —— 见类注释（jacoco.xml 合法带 DOCTYPE）
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            //  兜底：即便某个实现忽略上面的 feature，外部实体也只会拿到空流，绝不读文件 / 访问网络。
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            builder.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) {
                    // 报告里的告警不改变结论：构建产物没有"可继续"的告警语义。
                }

                @Override
                public void error(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            });
            return builder;
        } catch (ParserConfigurationException e) {
            throw new IOException("无法初始化 XML 解析器", e);
        }
    }
}
