package com.example.gis.service;

import com.example.gis.common.BizException;
import com.example.gis.service.AccessibilityService.Computation;
import com.example.gis.service.AccessibilityService.Decay;
import com.example.gis.service.AccessibilityService.Link;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 2SFCA 单元测试（CHK-TEST-BE-2SFCA，用例逐字对应 SPEC/06-testing.md §4.7）。
 * 全部使用内存构造的假矩阵，不依赖 OD 文件与数据库。
 */
@DisplayName("2SFCA 可达性计算")
class AccessibilityServiceTest {

    private static final int THRESHOLD = 10;

    private static Computation compute(Double[] capacity, double[] demand, List<Link> links,
                                       Decay decay, int threshold) {
        return AccessibilityService.computeScores(capacity, demand, links, threshold, decay);
    }

    @Test
    @DisplayName("TC-2SFCA-1：1 设施 S=100，1 居住点 D=100，t=0，BINARY → R=1，A=1")
    void tc1BasicCorrectness() {
        Computation result = compute(new Double[]{100.0}, new double[]{100},
                List.of(new Link(0, 0, 0)), Decay.BINARY, THRESHOLD);

        assertThat(result.rates()[0]).isEqualTo(1.0);
        assertThat(result.scores()[0]).isEqualTo(1.0);
        assertThat(result.capacityFallback()).isFalse();
    }

    @Test
    @DisplayName("TC-2SFCA-2：1 设施，2 居住点各 D=100，t=0 → R=0.5，各 A=0.5")
    void tc2DenominatorAccumulates() {
        Computation result = compute(new Double[]{100.0}, new double[]{100, 100},
                List.of(new Link(0, 0, 0), new Link(0, 1, 0)), Decay.BINARY, THRESHOLD);

        assertThat(result.rates()[0]).isEqualTo(0.5);
        assertThat(result.scores()).containsExactly(0.5, 0.5);
    }

    @Test
    @DisplayName("TC-2SFCA-3：居住点 t > threshold → 分母不含该点，A=0")
    void tc3ThresholdTruncation() {
        Computation result = compute(new Double[]{100.0}, new double[]{100},
                List.of(new Link(0, 0, 20)), Decay.BINARY, THRESHOLD);

        assertThat(result.rates()[0]).isEqualTo(0.0);
        assertThat(result.scores()[0]).isEqualTo(0.0);
    }

    @Test
    @DisplayName("TC-2SFCA-4：设施 S=null → 按 S=1 计算，capacityFallback=true")
    void tc4CapacityFallback() {
        Computation result = compute(new Double[]{null}, new double[]{100},
                List.of(new Link(0, 0, 0)), Decay.BINARY, THRESHOLD);

        assertThat(result.capacityFallback()).isTrue();
        assertThat(result.rates()[0]).isEqualTo(0.01);
        assertThat(result.scores()[0]).isEqualTo(0.01);
    }

    @Test
    @DisplayName("TC-2SFCA-5：分母为 0（无需求点）→ R=0，不抛异常")
    void tc5ZeroDenominator() {
        Computation result = compute(new Double[]{100.0}, new double[]{100},
                List.of(), Decay.BINARY, THRESHOLD);

        assertThat(result.rates()[0]).isEqualTo(0.0);
        assertThat(result.scores()[0]).isEqualTo(0.0);
    }

    @Test
    @DisplayName("TC-2SFCA-6：GAUSSIAN，t=threshold/2 → f(t)=exp(-0.5)≈0.6065")
    void tc6GaussianDecay() {
        assertThat(Decay.GAUSSIAN.factor(THRESHOLD / 2.0, THRESHOLD))
                .isCloseTo(Math.exp(-0.5), within(1e-4));

        // 单一供需点时 R 与 f 互逆，A 应回到 1，验证两步公式衔接正确
        Computation result = compute(new Double[]{100.0}, new double[]{100},
                List.of(new Link(0, 0, THRESHOLD / 2.0)), Decay.GAUSSIAN, THRESHOLD);
        assertThat(result.scores()[0]).isCloseTo(1.0, within(1e-9));
    }

    @Test
    @DisplayName("LINEAR：t=threshold/2 → f(t)=0.5，阈值边界处为 0")
    void linearDecay() {
        assertThat(Decay.LINEAR.factor(THRESHOLD / 2.0, THRESHOLD)).isEqualTo(0.5);
        assertThat(Decay.LINEAR.factor(THRESHOLD, THRESHOLD)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("BINARY：阈值内恒为 1")
    void binaryDecay() {
        assertThat(Decay.BINARY.factor(0, THRESHOLD)).isEqualTo(1.0);
        assertThat(Decay.BINARY.factor(THRESHOLD, THRESHOLD)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("清洗表目录按 od.dataDir 解析，不随 od.matrixPath 漂移")
    void dataDirShouldNotFollowMatrixPath() {
        // 矩阵在 data/od/ 下、清洗表在 data/clean/ 下，两者的父目录不是同一层。
        // 2026-12-01 od.matrixPath 统一到 ./data/od/od_matrix.csv 后，
        // 若仍用 matrix.getParent() 推目录会去 data/od/clean/ 找表 → 2002。
        AccessibilityService service = new AccessibilityService(null, null);

        Path dir = service.resolveDir(projectRoot().resolve("data").toString());
        assertThat(dir.resolve("clean").resolve("facility_clean.csv")).exists();
        assertThat(dir.resolve("clean").resolve("residential_clean.csv")).exists();
        // 矩阵可以换目录，清洗表路径不受影响
        assertThat(dir.resolve("od").resolve("od_matrix.csv")).exists();
    }

    /**
     * 定位项目根目录。
     *
     * <p>原来直接用相对路径 {@code ./data}，隐含"工作目录=项目根"的假设；
     * 而 Surefire 的工作目录是 {@code backend/}，于是这条用例在 mvn test 下恒红
     * （IDE 里跑又恰好绿），等于把回归保护废掉了。这里从当前目录逐级上溯，找得到
     * {@code data/clean} 的那一层就是根，Maven、IDE、CI 都成立。
     *
     * @return 项目根目录绝对路径；找不到时回落当前目录
     */
    private static Path projectRoot() {
        Path current = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 4 && current != null; depth++) {
            if (Files.isDirectory(current.resolve("data").resolve("clean"))) {
                return current;
            }
            current = current.getParent();
        }
        return Path.of("").toAbsolutePath();
    }

    @Test
    @DisplayName("od.dataDir 为空时回落当前目录，不抛异常")
    void blankDataDirShouldFallbackToCwd() {
        AccessibilityService service = new AccessibilityService(null, null);
        assertThat(service.resolveDir("")).isEqualTo(Path.of("."));
        assertThat(service.resolveDir(null)).isEqualTo(Path.of("."));
    }

    @Test
    @DisplayName("指纹含数据版本：矩阵换了指纹就变，旧缓存不命中")
    void fingerprintShouldIncludeDataVersion() {
        AccessibilityService service = new AccessibilityService(null, new ObjectMapper());

        String before = service.fingerprint("CHC", 10, Decay.GAUSSIAN, null, "od[9180419@1000]");
        String after = service.fingerprint("CHC", 10, Decay.GAUSSIAN, null, "od[6857892@2000]");
        assertThat(after).isNotEqualTo(before);
        assertThat(after).contains("dataVersion");

        // 不传数据版本时保持历史任务的指纹形态（无 dataVersion 键），
        // 使「新版本首次调用必然重算、旧缓存自动失效」同时成立
        assertThat(service.fingerprint("CHC", 10, Decay.GAUSSIAN, null)).doesNotContain("dataVersion");
    }

    @Test
    @DisplayName("bbox 入指纹：同一矩形不同框不能命中同一份缓存")
    void fingerprintShouldIncludeBbox() {
        AccessibilityService service = new AccessibilityService(null, new ObjectMapper());

        String a = service.fingerprint("HSP", 15, Decay.GAUSSIAN, null, "114.4682,30.6002,114.4927,30.6152", null);
        String b = service.fingerprint("HSP", 15, Decay.GAUSSIAN, null, "114.3000,30.5000,114.3200,30.5200", null);
        assertThat(a).isNotEqualTo(b).contains("bbox");

        // 只有空格差异视为同一范围，避免前端格式化差异把缓存拆成两份
        String spaced = service.fingerprint("HSP", 15, Decay.GAUSSIAN, null,
                "114.4682, 30.6002, 114.4927, 30.6152", null);
        assertThat(spaced).isEqualTo(a);

        // 不带框时保持历史指纹形态，旧缓存仍可命中
        assertThat(service.fingerprint("HSP", 15, Decay.GAUSSIAN, null)).doesNotContain("bbox");
    }

    @Test
    @DisplayName("parseBbox：空值不限范围，非法格式 1002，越界/非有序 1003")
    void parseBboxShouldValidate() {
        assertThat(AccessibilityService.parseBbox(null)).isNull();
        assertThat(AccessibilityService.parseBbox("  ")).isNull();
        assertThat(AccessibilityService.parseBbox("114.1,30.1,114.2,30.2"))
                .containsExactly(114.1, 30.1, 114.2, 30.2);

        assertThatThrownBy(() -> AccessibilityService.parseBbox("114.1,30.1,114.2"))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> AccessibilityService.parseBbox("114.1,30.1,114.2,abc"))
                .isInstanceOf(BizException.class);
        // minLon > maxLon（顺序颠倒）
        assertThatThrownBy(() -> AccessibilityService.parseBbox("114.5,30.1,114.2,30.2"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("dataVersion 取自文件大小与 mtime，文件一变值就变")
    void dataVersionShouldTrackFiles() throws IOException {
        AccessibilityService service = new AccessibilityService(null, null);
        Path tmp = Files.createTempFile("od_matrix", ".csv");
        try {
            Files.writeString(tmp, "facCode,resCode,minutes\n");
            String v1 = service.dataVersion(tmp, tmp, tmp);
            Files.writeString(tmp, "facCode,resCode,minutes\nF1,R1,3.5\n");
            String v2 = service.dataVersion(tmp, tmp, tmp);
            assertThat(v1).isNotEqualTo(v2);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
