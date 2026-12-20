package io.github.xhjiang.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

/** 单价单位为每千 Token 的计费金额，普通输入不含缓存。 */
public final class Pricing {
    private Pricing() {}

    // 统一在金额边界取 12 位小数。单价和倍率超过存储精度时拒绝，避免两种存储口径不同。
    static BigDecimal money(BigDecimal value) {
        return value.setScale(12, RoundingMode.HALF_UP);
    }

    private static BigDecimal decimal(BigDecimal value, boolean positive) {
        if (value.signum() < 0 || (positive && value.signum() == 0)) {
            throw new IllegalArgumentException("价格不能为负，倍率必须为正");
        }
        return value.setScale(12, RoundingMode.UNNECESSARY);
    }

    public record Usage(long input, long output, long cacheRead, long cacheWrite, boolean estimated) {
        public Usage {
            if (input < 0 || output < 0 || cacheRead < 0 || cacheWrite < 0) {
                throw new IllegalArgumentException("Token 数不能为负");
            }
            Math.addExact(Math.addExact(input, cacheRead), Math.addExact(output, cacheWrite));
        }

        /** OpenAI 返回的 prompt_tokens 包含 cached_tokens，不能把两者直接相加。 */
        public static Usage chat(long prompt, long cached, long output) {
            if (cached > prompt) throw new IllegalArgumentException("缓存读取超过输入总量");
            return new Usage(prompt - cached, output, cached, 0, false);
        }

        public long prompt() { return input + cacheRead + cacheWrite; }
        public long total() { return prompt() + output; }

        /** 断流时上游可能只回传了占位用量。按字节估算缺失部分并标明来源。 */
        public Usage finish(int requestBytes, long emittedBytes, boolean complete) {
            if (requestBytes < 0 || emittedBytes < 0) throw new IllegalArgumentException("负字节数");
            long in = prompt() == 0 ? ceilQuarter(requestBytes) : input;
            long out = (output == 0 || !complete) ? Math.max(output, ceilQuarter(emittedBytes)) : output;
            return new Usage(in, out, cacheRead, cacheWrite, estimated || in != input || out != output);
        }

        private static long ceilQuarter(long n) {
            return n / 4 + (n % 4 == 0 ? 0 : 1);
        }
    }

    /** 请求进入时固定价格表、模型组倍率。跨峰谷时段按完成时间选取单价。 */
    public record Plan(BigDecimal input, BigDecimal output, BigDecimal read, BigDecimal write,
                       boolean peakEnabled, BigDecimal offInput, BigDecimal offOutput,
                       BigDecimal groupRate) {
        public Plan {
            input = decimal(input, false);
            output = decimal(output, false);
            read = decimal(read, false);
            write = decimal(write, false);
            offInput = decimal(offInput, false);
            offOutput = decimal(offOutput, false);
            groupRate = decimal(groupRate, true);
        }

        public BigDecimal estimate(int requestBytes, int maxOutput, BigDecimal userRate) {
            if (requestBytes <= 0 || maxOutput <= 0) throw new IllegalArgumentException("请求与上限必须有效");
            long prompt = requestBytes / 3L + 1;
            BigDecimal inPrice = input.max(read).max(write);
            BigDecimal outPrice = output;
            if (peakEnabled) {
                inPrice = inPrice.max(offInput);
                outPrice = outPrice.max(offOutput);
            }
            BigDecimal basis = price(inPrice, prompt).add(price(outPrice, maxOutput));
            return target(basis, userRate).max(new BigDecimal("0.000001"));
        }

        public BigDecimal basis(Usage usage, Instant completedAt) {
            Objects.requireNonNull(completedAt);
            boolean off = peakEnabled && !isPeak(completedAt);
            BigDecimal inPrice = off && offInput.signum() > 0 ? offInput : input;
            BigDecimal outPrice = off && offOutput.signum() > 0 ? offOutput : output;
            BigDecimal sum = price(inPrice, usage.input()).add(price(outPrice, usage.output()))
                    .add(price(read.signum() > 0 ? read : inPrice, usage.cacheRead()))
                    .add(price(write.signum() > 0 ? write : inPrice, usage.cacheWrite()));
            if (usage.total() > 0 && sum.signum() == 0) return money(new BigDecimal("0.000001"));
            return money(sum);
        }

        public BigDecimal target(BigDecimal basis, BigDecimal userRate) {
            return money(basis.multiply(groupRate).multiply(decimal(userRate, true)));
        }

        private static BigDecimal price(BigDecimal unitPrice, long count) {
            return unitPrice.multiply(BigDecimal.valueOf(count)).movePointLeft(3);
        }

        private static boolean isPeak(Instant at) {
            ZonedDateTime t = at.atZone(ZoneId.of("Asia/Shanghai"));
            int hour = t.getHour();
            return t.getDayOfWeek().getValue() <= 5
                    && ((hour >= 9 && hour < 12) || (hour >= 14 && hour < 18));
        }
    }
}
