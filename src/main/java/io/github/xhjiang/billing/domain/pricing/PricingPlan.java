package io.github.xhjiang.billing.domain.pricing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;

/** 请求进入时固定价格表、模型组倍率。跨峰谷时段按完成时间选取单价。 */
public record PricingPlan(
        BigDecimal inputPrice,
        BigDecimal outputPrice,
        BigDecimal cacheReadPrice,
        BigDecimal cacheWritePrice,
        boolean peakEnabled,
        BigDecimal offPeakInputPrice,
        BigDecimal offPeakOutputPrice,
        BigDecimal groupRate) {
    private static final BigDecimal MINIMUM_AMOUNT = new BigDecimal("0.000001");

    public PricingPlan {
        inputPrice = decimal(inputPrice, false);
        outputPrice = decimal(outputPrice, false);
        cacheReadPrice = decimal(cacheReadPrice, false);
        cacheWritePrice = decimal(cacheWritePrice, false);
        offPeakInputPrice = decimal(offPeakInputPrice, false);
        offPeakOutputPrice = decimal(offPeakOutputPrice, false);
        groupRate = decimal(groupRate, true);
    }

    /** 单价按每千 Token 计，预扣使用可能生效的最高单价。 */
    public BigDecimal estimate(int requestBytes, int maxOutput, BigDecimal userRate) {
        if (requestBytes <= 0 || maxOutput <= 0) {
            throw new IllegalArgumentException("请求与上限必须有效");
        }
        long prompt = requestBytes / 3L + 1;
        BigDecimal inPrice = inputPrice.max(cacheReadPrice).max(cacheWritePrice);
        BigDecimal outPrice = outputPrice;
        if (peakEnabled) {
            inPrice = inPrice.max(offPeakInputPrice);
            outPrice = outPrice.max(offPeakOutputPrice);
        }
        BigDecimal basis = price(inPrice, prompt).add(price(outPrice, maxOutput));
        return target(basis, userRate).max(MINIMUM_AMOUNT);
    }

    public BigDecimal basis(TokenUsage usage, Instant completedAt) {
        Objects.requireNonNull(completedAt);
        boolean off = peakEnabled && !PeakSchedule.isPeak(completedAt);
        BigDecimal inPrice = off && offPeakInputPrice.signum() > 0 ? offPeakInputPrice : inputPrice;
        BigDecimal outPrice =
                off && offPeakOutputPrice.signum() > 0 ? offPeakOutputPrice : outputPrice;
        BigDecimal readPrice = cacheReadPrice.signum() > 0 ? cacheReadPrice : inPrice;
        BigDecimal writePrice = cacheWritePrice.signum() > 0 ? cacheWritePrice : inPrice;
        BigDecimal sum =
                price(inPrice, usage.input())
                        .add(price(outPrice, usage.output()))
                        .add(price(readPrice, usage.cacheRead()))
                        .add(price(writePrice, usage.cacheWrite()));
        if (usage.total() > 0 && sum.signum() == 0) {
            return money(MINIMUM_AMOUNT);
        }
        return money(sum);
    }

    public BigDecimal target(BigDecimal basis, BigDecimal userRate) {
        return money(basis.multiply(groupRate).multiply(decimal(userRate, true)));
    }

    private static BigDecimal price(BigDecimal unitPrice, long count) {
        return unitPrice.multiply(BigDecimal.valueOf(count)).movePointLeft(3);
    }

    // 统一在金额边界取 12 位小数。单价和倍率超过存储精度时拒绝，避免两种存储口径不同。
    private static BigDecimal money(BigDecimal value) {
        return value.setScale(12, RoundingMode.HALF_UP);
    }

    private static BigDecimal decimal(BigDecimal value, boolean positive) {
        if (value.signum() < 0 || (positive && value.signum() == 0)) {
            throw new IllegalArgumentException("价格不能为负，倍率必须为正");
        }
        return value.setScale(12, RoundingMode.UNNECESSARY);
    }
}
