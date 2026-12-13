package com.bloxbean.cardano.client.supplier.ogmios.dto;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

@Getter
@Setter
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class MinFeeReferenceScriptsDto {
    private int range;
    private BigDecimal base;
    // Ogmios supplies a decimal, so the original numerator and denominator cannot be recovered reliably.
    private BigDecimal multiplier;

    /**
     * Sets the reference script fee parameters: {@code base} is the price per byte, {@code range} the tier size
     * (refScriptCostStride) and {@code multiplier} the tier factor (refScriptCostMultiplier).
     *
     * @param protocolParams the protocol parameters to set them on
     */
    public void applyTo(ProtocolParams protocolParams) {
        protocolParams.setMinFeeRefScriptCostPerByte(base);
        if (range > 0)
            protocolParams.setRefScriptCostStride(range);
        if (multiplier != null && multiplier.signum() > 0)
            protocolParams.setRefScriptCostMultiplier(multiplier);
    }
}
