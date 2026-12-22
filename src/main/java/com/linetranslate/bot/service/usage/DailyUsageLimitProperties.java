package com.linetranslate.bot.service.usage;

import java.math.BigDecimal;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

/** How much AI usage (USD) one user, and one group or room, may cause per day. 0 means no limit. */
@Component
@Validated
@ConfigurationProperties(prefix = "app.daily-limit")
public class DailyUsageLimitProperties {

    @NotNull
    @DecimalMin("0")
    private BigDecimal userTextUsd = new BigDecimal("1");

    @NotNull
    @DecimalMin("0")
    private BigDecimal groupTextUsd = new BigDecimal("3");

    @NotNull
    @DecimalMin("0")
    private BigDecimal userImageUsd = new BigDecimal("10");

    @NotNull
    @DecimalMin("0")
    private BigDecimal groupImageUsd = new BigDecimal("20");

    public BigDecimal getUserTextUsd() {
        return userTextUsd;
    }

    public void setUserTextUsd(BigDecimal userTextUsd) {
        this.userTextUsd = userTextUsd;
    }

    public BigDecimal getGroupTextUsd() {
        return groupTextUsd;
    }

    public void setGroupTextUsd(BigDecimal groupTextUsd) {
        this.groupTextUsd = groupTextUsd;
    }

    public BigDecimal getUserImageUsd() {
        return userImageUsd;
    }

    public void setUserImageUsd(BigDecimal userImageUsd) {
        this.userImageUsd = userImageUsd;
    }

    public BigDecimal getGroupImageUsd() {
        return groupImageUsd;
    }

    public void setGroupImageUsd(BigDecimal groupImageUsd) {
        this.groupImageUsd = groupImageUsd;
    }
}
