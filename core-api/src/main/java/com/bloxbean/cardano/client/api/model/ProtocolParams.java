package com.bloxbean.cardano.client.api.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProtocolParams {
    private Integer minFeeA;
    private Integer minFeeB;
    private Integer maxBlockSize;
    private Integer maxTxSize;
    private Integer maxBlockHeaderSize;
    private String keyDeposit;
    private String poolDeposit;
    @JsonProperty("e_max")
    private Integer eMax;
    @JsonProperty("n_opt")
    private Integer nOpt;
    private BigDecimal a0;
    private BigDecimal rho;
    private BigDecimal tau;
    private BigDecimal decentralisationParam;
    private String extraEntropy;
    private Integer protocolMajorVer;
    private Integer protocolMinorVer;
    private String minUtxo;
    private String minPoolCost;
    private String nonce;

    //Alonzo changes
    @Deprecated
    /**
     * Use costModelsRaw instead of costModels. costModelsRaw is a list of costs in the order of the language's built-in functions.
     */
    private LinkedHashMap<String, LinkedHashMap<String, Long>> costModels;
    @JsonProperty("cost_models_raw")
    private LinkedHashMap<String, List<Long>> costModelsRaw;
    private BigDecimal priceMem;
    private BigDecimal priceStep;
    private String maxTxExMem;
    private String maxTxExSteps;
    private String maxBlockExMem;
    private String maxBlockExSteps;
    private String maxValSize;
    private BigDecimal collateralPercent;
    private Integer maxCollateralInputs;

    //Cost per UTxO word for Alonzo.
    //Cost per UTxO byte for Babbage and later.
    private String coinsPerUtxoSize;
    @Deprecated
    private String coinsPerUtxoWord;

    //Conway Era
    //Pool voting thresholds
    private BigDecimal pvtMotionNoConfidence;
    private BigDecimal pvtCommitteeNormal;
    private BigDecimal pvtCommitteeNoConfidence;
    private BigDecimal pvtHardForkInitiation;
    @JsonProperty("pvt_p_p_security_group")
    private BigDecimal pvtPPSecurityGroup;

    //Drep vote thresholds
    private BigDecimal dvtMotionNoConfidence;
    private BigDecimal dvtCommitteeNormal;
    private BigDecimal dvtCommitteeNoConfidence;
    private BigDecimal dvtUpdateToConstitution;
    private BigDecimal dvtHardForkInitiation;

    @JsonProperty("dvt_p_p_network_group")
    private BigDecimal dvtPPNetworkGroup;
    @JsonProperty("dvt_p_p_economic_group")
    private BigDecimal dvtPPEconomicGroup;
    @JsonProperty("dvt_p_p_technical_group")
    private BigDecimal dvtPPTechnicalGroup;
    @JsonProperty("dvt_p_p_gov_group")
    private BigDecimal dvtPPGovGroup;
    private BigDecimal dvtTreasuryWithdrawal;

    private Integer committeeMinSize;
    private Integer committeeMaxTermLength;
    private Integer govActionLifetime;
    private BigInteger govActionDeposit;
    private BigInteger drepDeposit;
    private Integer drepActivity;
    private BigDecimal minFeeRefScriptCostPerByte;

    //Dijkstra Era
    //Reference script fee tiers: the size of a tier in bytes (parameter 36, refScriptCostStride) and the factor the
    //price per byte grows by from one tier to the next (parameter 37, refScriptCostMultiplier). Before Dijkstra they
    //are fixed at 25600 and 1.2; when null, fee calculation uses those values.
    private Integer refScriptCostStride;
    /**
     * Decimal multiplier supplied by the backend. A rounded decimal for a non-terminating ratio such as 4/3
     * can produce a different fee from the ledger, even when the sum is rounded only once.
     */
    private BigDecimal refScriptCostMultiplier;
}
