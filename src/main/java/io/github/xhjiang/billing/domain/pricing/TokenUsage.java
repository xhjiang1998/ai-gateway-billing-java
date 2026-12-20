package io.github.xhjiang.billing.domain.pricing;

/** 普通输入不含缓存读取和写入，prompt() 返回总输入量。 */
public record TokenUsage(
        long input, long output, long cacheRead, long cacheWrite, boolean estimated) {
    public TokenUsage {
        if (input < 0 || output < 0 || cacheRead < 0 || cacheWrite < 0) {
            throw new IllegalArgumentException("Token 数不能为负");
        }
        Math.addExact(Math.addExact(input, cacheRead), Math.addExact(output, cacheWrite));
    }

    /** OpenAI 返回的 prompt_tokens 包含 cached_tokens，不能把两者直接相加。 */
    public static TokenUsage chat(long prompt, long cached, long output) {
        if (cached > prompt) {
            throw new IllegalArgumentException("缓存读取超过输入总量");
        }
        return new TokenUsage(prompt - cached, output, cached, 0, false);
    }

    public long prompt() {
        return input + cacheRead + cacheWrite;
    }

    public long total() {
        return prompt() + output;
    }

    /** 断流时上游可能只回传了占位用量。按字节估算缺失部分并标明来源。 */
    public TokenUsage finish(int requestBytes, long emittedBytes, boolean complete) {
        if (requestBytes < 0 || emittedBytes < 0) {
            throw new IllegalArgumentException("负字节数");
        }
        long in = prompt() == 0 ? ceilQuarter(requestBytes) : input;
        long out =
                (output == 0 || !complete) ? Math.max(output, ceilQuarter(emittedBytes)) : output;
        return new TokenUsage(
                in, out, cacheRead, cacheWrite, estimated || in != input || out != output);
    }

    private static long ceilQuarter(long n) {
        return n / 4 + (n % 4 == 0 ? 0 : 1);
    }
}
