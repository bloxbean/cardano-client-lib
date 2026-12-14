package com.bloxbean.cardano.client.api.helper.impl;

import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Reference script fee tiers from protocol parameters 36 (stride) and 37 (multiplier), with Conway's fixed values when
 * they are absent.
 */
class RefScriptFeeParamsTest {

    private static final BigDecimal COST_PER_BYTE = BigDecimal.valueOf(15);

    private FeeCalculationServiceImpl service(ProtocolParams pp) {
        return new FeeCalculationServiceImpl(mock(UtxoSupplier.class), () -> pp);
    }

    private ProtocolParams params(Integer stride, BigDecimal multiplier) {
        ProtocolParams pp = new ProtocolParams();
        pp.setMinFeeRefScriptCostPerByte(COST_PER_BYTE);
        pp.setRefScriptCostStride(stride);
        pp.setRefScriptCostMultiplier(multiplier);
        return pp;
    }

    @Test
    void withoutParams_usesConwayConstants() throws ApiException {
        FeeCalculationServiceImpl service = service(params(null, null));
        long size = 80_000;

        BigInteger fee = service.tierRefScriptFee(size);

        assertThat(fee).isEqualTo(service.tierRefScriptFee(new BigDecimal("1.2"), 25_600, COST_PER_BYTE, size));
        // 25600*15 + 25600*18 + 25600*21.6 + 3200*25.92
        assertThat(fee).isEqualTo(BigInteger.valueOf(1_480_704));
    }

    @Test
    void withParams_usesStrideAndMultiplier() throws ApiException {
        FeeCalculationServiceImpl service = service(params(10_000, new BigDecimal("2")));

        BigInteger fee = service.tierRefScriptFee(25_000);

        // 10000*15 + 10000*30 + 5000*60
        assertThat(fee).isEqualTo(BigInteger.valueOf(750_000));
        assertThat(fee).isNotEqualTo(service(params(null, null)).tierRefScriptFee(25_000));
    }

    @Test
    void roundsDownOnlyAfterSummingAllTiers() throws ApiException {
        ProtocolParams pp = params(1, new BigDecimal("1.5"));
        pp.setMinFeeRefScriptCostPerByte(BigDecimal.ONE);

        // 1 + 1.5 + 2.25 + 3.375 = 8.125. Rounding each tier separately would give 7.
        assertThat(service(pp).tierRefScriptFee(4)).isEqualTo(BigInteger.valueOf(8));
    }

    @Test
    void withOnlyOneParam_fallsBackForTheOther() throws ApiException {
        long size = 60_000;
        assertThat(service(params(10_000, null)).tierRefScriptFee(size))
                .isEqualTo(service(params(null, null)).tierRefScriptFee(new BigDecimal("1.2"), 10_000, COST_PER_BYTE, size));
        assertThat(service(params(null, new BigDecimal("1.5"))).tierRefScriptFee(size))
                .isEqualTo(service(params(null, null)).tierRefScriptFee(new BigDecimal("1.5"), 25_600, COST_PER_BYTE, size));
    }

    @Test
    void nonPositiveParams_fallBackToConwayConstants() {
        ProtocolParams pp = params(0, BigDecimal.ZERO);
        assertThat(FeeCalculationServiceImpl.refScriptCostStride(pp)).isEqualTo(25_600);
        assertThat(FeeCalculationServiceImpl.refScriptCostMultiplier(pp)).isEqualByComparingTo("1.2");
    }

    @Test
    void protocolParamsJson_readsSnakeCaseNames() throws Exception {
        String json = "{\"min_fee_ref_script_cost_per_byte\": 15, \"ref_script_cost_stride\": 25600,"
                + " \"ref_script_cost_multiplier\": 1.2}";

        ProtocolParams pp = new ObjectMapper().readValue(json, ProtocolParams.class);

        assertThat(pp.getRefScriptCostStride()).isEqualTo(25_600);
        assertThat(pp.getRefScriptCostMultiplier()).isEqualByComparingTo("1.2");
        assertThat(new ObjectMapper().writeValueAsString(pp))
                .contains("\"ref_script_cost_stride\":25600")
                .contains("\"ref_script_cost_multiplier\":1.2");
    }
}
