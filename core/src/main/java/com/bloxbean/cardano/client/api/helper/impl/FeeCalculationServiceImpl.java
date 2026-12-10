package com.bloxbean.cardano.client.api.helper.impl;

import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.exception.InsufficientBalanceException;
import com.bloxbean.cardano.client.api.helper.FeeCalculationService;
import com.bloxbean.cardano.client.api.helper.TransactionBuilder;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.exception.AddressExcepion;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.metadata.Metadata;
import com.bloxbean.cardano.client.transaction.model.MintTransaction;
import com.bloxbean.cardano.client.transaction.model.PaymentTransaction;
import com.bloxbean.cardano.client.transaction.model.TransactionDetailsParams;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.util.HexUtil;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static com.bloxbean.cardano.client.common.CardanoConstants.LOVELACE;

@Slf4j
public class FeeCalculationServiceImpl implements FeeCalculationService {
    //A dummy fee which is used during regular fee calculation
    private final static BigInteger DUMMY_FEE = BigInteger.valueOf(170000);

    //A very minimum fee which is used during retry after InsufficientBalanceException.
    //Here the goal is to make the fee calculation successful by reducing cost during transaction building.
    private final static BigInteger MIN_DUMMY_FEE = BigInteger.valueOf(100000);

    //Conway's fixed reference script fee tiers, used when the protocol parameters do not carry them (before Dijkstra)
    static final BigDecimal DEFAULT_REF_SCRIPT_COST_MULTIPLIER = BigDecimal.valueOf(1.2);
    static final int DEFAULT_REF_SCRIPT_COST_STRIDE = 25_600;

    private TransactionBuilder transactionBuilder;
    private ProtocolParamsSupplier protocolParamsSupplier;

    public FeeCalculationServiceImpl(UtxoSupplier utxoSupplier, ProtocolParamsSupplier protocolParamsSupplier) {
        this.transactionBuilder = new TransactionBuilder(utxoSupplier, protocolParamsSupplier);
        this.protocolParamsSupplier = protocolParamsSupplier;
    }

    public FeeCalculationServiceImpl(TransactionBuilder transactionBuilder) {
        this.transactionBuilder = transactionBuilder;
        this.protocolParamsSupplier = transactionBuilder.getProtocolParamsSupplier();
    }

    @Override
    public BigInteger calculateFee(PaymentTransaction paymentTransaction, TransactionDetailsParams detailsParams,
                                   Metadata metadata) throws ApiException, CborSerializationException, AddressExcepion {
        ProtocolParams protocolParams = protocolParamsSupplier.getProtocolParams();
        if(protocolParams == null)
            throw new ApiException("Unable to fetch protocol parameters to calculate the fee");

        return calculateFee(paymentTransaction, detailsParams, metadata, protocolParams);
    }

    @Override
    public BigInteger calculateFee(PaymentTransaction paymentTransaction, TransactionDetailsParams detailsParams,
                                   Metadata metadata, ProtocolParams protocolParams) throws CborSerializationException, AddressExcepion, ApiException {

        PaymentTransaction clonePaymentTransaction = paymentTransaction.toBuilder().build();
        if(clonePaymentTransaction.getFee() == null || clonePaymentTransaction.getFee().compareTo(DUMMY_FEE) == -1) //Just a dummy fee
            clonePaymentTransaction.setFee(DUMMY_FEE); //Set a min fee just for calculation purpose if not set

        String txnCBORHash;
        try {
            //Build transaction
            txnCBORHash = transactionBuilder.createSignedTransaction(Arrays.asList(clonePaymentTransaction), detailsParams, metadata);
        } catch (InsufficientBalanceException e) {
            if (LOVELACE.equals(clonePaymentTransaction.getUnit())) {
                clonePaymentTransaction.setFee(MIN_DUMMY_FEE);
                clonePaymentTransaction.setAmount(clonePaymentTransaction.getAmount().subtract(MIN_DUMMY_FEE));
                txnCBORHash = transactionBuilder.createSignedTransaction(Arrays.asList(clonePaymentTransaction), detailsParams, metadata);
            } else
                throw e;
        }

        //Calculate fee
        return doFeeCalculationFromTxnSize(HexUtil.decodeHexString(txnCBORHash), protocolParams);
    }

    @Override
    public BigInteger calculateFee(MintTransaction mintTransaction, TransactionDetailsParams detailsParams, Metadata metadata)
            throws ApiException, CborSerializationException, AddressExcepion {
        ProtocolParams protocolParams = protocolParamsSupplier.getProtocolParams();
        if(protocolParams == null)
            throw new ApiException("Unable to fetch protocol parameters to calculate the fee");

        return calculateFee(mintTransaction, detailsParams, metadata, protocolParams);
    }

    @Override
    public BigInteger calculateFee(MintTransaction mintTransaction, TransactionDetailsParams detailsParams,
                                   Metadata metadata, ProtocolParams protocolParams) throws ApiException,
            CborSerializationException, AddressExcepion {
        if(mintTransaction.getFee() == null || mintTransaction.getFee().compareTo(DUMMY_FEE) == -1) //Just a dummy fee
            mintTransaction.setFee(DUMMY_FEE); //Set a min fee just for calcuation purpose if not set
        //Build transaction
        String txnCBORHash = transactionBuilder.createSignedMintTransaction(mintTransaction, detailsParams, metadata);

        //Calculate fee
        return doFeeCalculationFromTxnSize(HexUtil.decodeHexString(txnCBORHash), protocolParams);
    }

    @Override
    public BigInteger calculateFee(Transaction transaction) throws ApiException, CborSerializationException {
        ProtocolParams protocolParams = protocolParamsSupplier.getProtocolParams();
        if(protocolParams == null)
            throw new ApiException("Unable to fetch protocol parameters to calculate the fee");

        return calculateFee(transaction, protocolParams);
    }

    @Override
    public BigInteger calculateFee(Transaction transaction, ProtocolParams protocolParams) throws CborSerializationException {
        if(transaction.getBody().getFee() == null) //Just a dummy fee
            transaction.getBody().setFee(DUMMY_FEE); //Set a min fee just for calcuation purpose if not set

        byte[] serializedBytes = transaction.serialize();
        return doFeeCalculationFromTxnSize(serializedBytes, protocolParams);
    }

    @Override
    public BigInteger calculateFee(byte[] transaction) throws ApiException {
        ProtocolParams protocolParams = protocolParamsSupplier.getProtocolParams();
        if(protocolParams == null)
            throw new ApiException("Unable to fetch protocol parameters to calculate the fee");

        return calculateFee(transaction, protocolParams);
    }

    @Override
    public BigInteger calculateFee(byte[] transaction, ProtocolParams protocolParams) {
        return doFeeCalculationFromTxnSize(transaction, protocolParams);
    }

    @Override
    public BigInteger calculateFee(List<PaymentTransaction> paymentTransactions, TransactionDetailsParams detailsParams, Metadata metadata)
            throws ApiException, CborSerializationException, AddressExcepion {
        ProtocolParams protocolParams = protocolParamsSupplier.getProtocolParams();
        if(protocolParams == null)
            throw new ApiException("Unable to fetch protocol parameters to calculate the fee");

        return calculateFee(paymentTransactions, detailsParams, metadata, protocolParams);
    }

    @Override
    public BigInteger calculateFee(List<PaymentTransaction> paymentTransactions, TransactionDetailsParams detailsParams,
                                   Metadata metadata, ProtocolParams protocolParams) throws CborSerializationException, AddressExcepion, ApiException {
        //Clone
        List<PaymentTransaction> clonePaymentTransactions = paymentTransactions.stream()
                .map(paymentTransaction -> paymentTransaction.toBuilder().build())
                .collect(Collectors.toList());

        //Set fee only for the first payment transaction. NULL for others
        clonePaymentTransactions.get(0).setFee(DUMMY_FEE);
        clonePaymentTransactions.stream().skip(1).forEach(paymentTransaction -> {
            paymentTransaction.setFee(null);
        });

        //Build transaction
        String txnCBORHash;
        try {
            txnCBORHash = transactionBuilder.createSignedTransaction(clonePaymentTransactions, detailsParams, metadata);
        } catch (InsufficientBalanceException exception) {
            //Update fee in the first payment transaction
            clonePaymentTransactions.get(0).setFee(MIN_DUMMY_FEE);
            //substract DUMMY_FEE from lovelace txn
            clonePaymentTransactions.stream().filter(paymentTransaction -> paymentTransaction.getUnit().equals(LOVELACE))
                    .findFirst()
                    .ifPresent(paymentTransaction -> {
                        paymentTransaction.setAmount(paymentTransaction.getAmount().subtract(MIN_DUMMY_FEE));
                    });

            txnCBORHash = transactionBuilder.createSignedTransaction(clonePaymentTransactions, detailsParams, metadata);
        }

        //Calculate fee
        return doFeeCalculationFromTxnSize(HexUtil.decodeHexString(txnCBORHash), protocolParams);
    }

    @Override
    public BigInteger calculateScriptFee(List<ExUnits> exUnitsList) throws ApiException {
        ProtocolParams protocolParams = protocolParamsSupplier.getProtocolParams();
        if(protocolParams == null)
            throw new ApiException("Unable to fetch protocol parameters to calculate the fee");

        return calculateScriptFee(exUnitsList, protocolParams);
    }

    @Override
    public BigInteger calculateScriptFee(List<ExUnits> exUnitsList, ProtocolParams protocolParams) {
        BigDecimal priceMem = protocolParams.getPriceMem();
        BigDecimal priceSteps = protocolParams.getPriceStep();

        BigDecimal scriptFee = BigDecimal.ZERO;
        for (ExUnits exUnits: exUnitsList) {
            BigDecimal memCost = new BigDecimal(exUnits.getMem()).multiply(priceMem);
            BigDecimal stepCost = new BigDecimal(exUnits.getSteps()).multiply(priceSteps);
            scriptFee = scriptFee.add(memCost.add(stepCost));
        }

        //round
        scriptFee = scriptFee.setScale(0, RoundingMode.CEILING);

        return scriptFee.toBigInteger();
    }

    @Override
    public BigInteger tierRefScriptFee(long refScriptsSize) throws ApiException {
        var protocolParams = protocolParamsSupplier.getProtocolParams();
        if(protocolParams == null)
            throw new ApiException("Unable to fetch protocol parameters to calculate the fee");

        BigDecimal minFeeRefScriptCostPerByte;
        if (protocolParams.getMinFeeRefScriptCostPerByte() != null) {
            minFeeRefScriptCostPerByte = protocolParams.getMinFeeRefScriptCostPerByte();
        } else {
            minFeeRefScriptCostPerByte = BigDecimal.ZERO;
            log.warn("No minFeeRefScriptCostPerByte found in protocol parameters. Using 0 as default value.");
        }

        return tierRefScriptFee(refScriptCostMultiplier(protocolParams), refScriptCostStride(protocolParams),
                minFeeRefScriptCostPerByte, refScriptsSize);
    }

    /**
     * The factor the reference script price per byte grows by per tier: protocol parameter 37 from Dijkstra, else
     * Conway's fixed 1.2.
     */
    static BigDecimal refScriptCostMultiplier(ProtocolParams protocolParams) {
        BigDecimal multiplier = protocolParams.getRefScriptCostMultiplier();
        if (multiplier != null && multiplier.signum() > 0)
            return multiplier;
        //https://github.com/IntersectMBO/cardano-ledger/blob/e77d4032a0b305baeabd5997df977ae579b2316e/eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs#L98
        return DEFAULT_REF_SCRIPT_COST_MULTIPLIER;
    }

    /**
     * The size in bytes of a reference script fee tier: protocol parameter 36 from Dijkstra, else Conway's fixed
     * 25 600 (25 KiB).
     */
    static int refScriptCostStride(ProtocolParams protocolParams) {
        Integer stride = protocolParams.getRefScriptCostStride();
        if (stride != null && stride > 0)
            return stride;
        return DEFAULT_REF_SCRIPT_COST_STRIDE;
    }

    public BigInteger tierRefScriptFee(BigDecimal multiplier, int sizeIncrement, BigDecimal minRefScriptCostPerByte, long refScriptsSize) {
        if (multiplier.compareTo(BigDecimal.ZERO) <= 0 || sizeIncrement <= 0) {
            throw new IllegalArgumentException("Size increment and multiplier must be positive");
        }

        BigDecimal acc = BigDecimal.ZERO;
        BigDecimal curTierPrice = minRefScriptCostPerByte;
        long remainingSize = refScriptsSize;

        while (remainingSize > 0) {
            if (remainingSize < sizeIncrement) {
                acc = acc.add(curTierPrice.multiply(BigDecimal.valueOf(remainingSize)));
                remainingSize = 0;
            } else {
                acc = acc.add(curTierPrice.multiply(BigDecimal.valueOf(sizeIncrement)));
                curTierPrice = curTierPrice.multiply(multiplier);
                remainingSize -= sizeIncrement;
            }
        }

        // Convert accumulated fee to BigInteger
        return acc.setScale(0, RoundingMode.DOWN).toBigInteger();
    }

    private BigInteger doFeeCalculationFromTxnSize(byte[] bytes, ProtocolParams protocolParams) {
        //a + b x size
        return BigInteger.valueOf((protocolParams.getMinFeeA() * bytes.length) + protocolParams.getMinFeeB());
    }
}
