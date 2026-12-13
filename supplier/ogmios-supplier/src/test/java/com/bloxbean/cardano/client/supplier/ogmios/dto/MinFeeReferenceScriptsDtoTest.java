package com.bloxbean.cardano.client.supplier.ogmios.dto;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MinFeeReferenceScriptsDtoTest {

    @Test
    void applyTo_mapsBaseRangeAndMultiplier() throws Exception {
        MinFeeReferenceScriptsDto dto = new ObjectMapper().readValue(
                "{\"range\": 25600, \"base\": 15.0, \"multiplier\": 1.2}", MinFeeReferenceScriptsDto.class);

        ProtocolParams pp = new ProtocolParams();
        dto.applyTo(pp);

        assertThat(pp.getMinFeeRefScriptCostPerByte()).isEqualByComparingTo("15");
        assertThat(pp.getRefScriptCostStride()).isEqualTo(25_600);
        assertThat(pp.getRefScriptCostMultiplier()).isEqualByComparingTo("1.2");
    }

    @Test
    void applyTo_leavesMissingTierParamsUnset() throws Exception {
        MinFeeReferenceScriptsDto dto = new ObjectMapper().readValue("{\"base\": 15.0}", MinFeeReferenceScriptsDto.class);

        ProtocolParams pp = new ProtocolParams();
        dto.applyTo(pp);

        assertThat(pp.getMinFeeRefScriptCostPerByte()).isEqualByComparingTo("15");
        assertThat(pp.getRefScriptCostStride()).isNull();
        assertThat(pp.getRefScriptCostMultiplier()).isNull();
    }
}
