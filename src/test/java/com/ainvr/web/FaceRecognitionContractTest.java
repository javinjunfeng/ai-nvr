package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** v2.5.0 家庭成员人脸识别与身份库前端契约（纯静态检查）。 */
class FaceRecognitionContractTest {

    private static final Path STATIC = Path.of("src/main/resources/static");

    @Test
    void faceRecognitionSettingsAndIdentityLibraryContractPresent() throws Exception {
        String js = Files.readString(STATIC.resolve("app.js"));
        String html = Files.readString(STATIC.resolve("index.html"));
        String css = Files.readString(STATIC.resolve("style.css"));

        assertTrue(html.contains("id=\"setFaceRecEnabled\""), "设置页缺少人脸识别开关");
        assertTrue(html.contains("id=\"setFaceThreshold\"") && html.contains("id=\"setFaceMargin\""),
                "设置页缺少阈值/间隔输入");
        assertTrue(html.contains("id=\"btnSaveFaceRec\"") && html.contains("id=\"btnSaveFaceRecTop\""),
                "设置页缺少身份识别保存按钮（开关下方与底部）");
        assertTrue(html.contains("id=\"btnDownloadYunet\"") && html.contains("id=\"btnDownloadSface\"")
                        && html.contains("id=\"btnDownloadCat\""),
                "设置页缺少三个模型各自的独立下载按钮");
        assertTrue(html.contains("id=\"yunetModelState\"") && html.contains("id=\"sfaceModelState\"")
                        && html.contains("id=\"catModelState\""),
                "设置页缺少三个模型各自的独立状态显示");
        assertTrue(html.contains("class=\"rec-model-grid\"") && html.contains("data-rec-model=\"yunet\"")
                        && html.contains("data-rec-model=\"sface\"") && html.contains("data-rec-model=\"cat\""),
                "设置页识别模型布局未按模型分开");
        assertTrue(html.contains("id=\"btnOpenIdentities\""), "设置页缺少身份库入口");
        assertTrue(html.contains("id=\"identityModal\""), "缺少身份库弹窗");
        assertTrue(html.contains("id=\"identityList\"") && html.contains("id=\"identityPickSelect\""),
                "缺少身份列表/事件选图身份选择");
        assertTrue(html.contains("id=\"btnIdentityEnrollSelected\""), "缺少从监控事件加入身份按钮");
        assertTrue(html.contains("默认关闭"), "人脸识别应说明默认关闭");
        assertTrue(html.contains("id=\"setYunetUrl\"") && html.contains("id=\"setSfaceUrl\"")
                        && html.contains("id=\"setCatModelUrl\""),
                "设置页缺少可自定义的识别模型下载地址输入");
        assertTrue(html.contains("id=\"setFaceMinPx\"") && html.contains("id=\"setCatMargin\"")
                        && html.contains("id=\"setCatMinPx\""),
                "设置页缺少完整识别参数输入");
        assertTrue(js.contains("function downloadRecModel"), "缺少单个模型独立下载逻辑");
        assertTrue(js.contains("api/ai/recognition/download-models/' + encodeURIComponent(model)"),
                "缺少按模型独立下载接口调用");
        assertTrue(html.contains("人脸相似度阈值") && html.contains("家猫相似度阈值")
                        && html.contains("定时抽帧识别间隔"),
                "设置页每个识别参数应带可见说明");

        assertTrue(js.contains("function loadFaceRecSettings"), "缺少人脸识别设置加载逻辑");
        assertTrue(js.contains("api/ai/recognition/config"), "缺少人脸识别配置接口调用");
        assertTrue(js.contains("api/ai/recognition/download-models"), "缺少人脸模型下载接口调用");
        assertTrue(js.contains("function faceRecBody") && js.contains("yunetUrl")
                        && js.contains("catModelUrl"),
                "缺少识别模型自定义下载地址提交逻辑");
        assertTrue(js.contains("if (state.faceRecLoaded)") && js.contains("numOr("),
                "保存 AI 检测设置时应联动保存身份识别，并对空输入做默认值兜底");
        assertTrue(js.contains("api/identities"), "缺少身份库接口调用");
        assertTrue(js.contains("function openIdentityModal") && js.contains("function uploadIdentityFiles"),
                "缺少身份库弹窗与上传逻辑");
        assertTrue(js.contains("eventId: ids[i]"), "缺少从事件快照注册样本调用");
        assertTrue(js.contains("identityName"), "事件卡片缺少身份标签渲染");
        assertTrue(js.contains("data-id-upload"), "身份库缺少样本上传入口");
        assertTrue(css.contains(".identity-list") && css.contains(".identity-event-pick"),
                "缺少身份库样式");
    }
}
