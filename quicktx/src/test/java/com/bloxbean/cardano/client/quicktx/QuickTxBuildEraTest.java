package com.bloxbean.cardano.client.quicktx;

import co.nstant.in.cbor.model.Array;
import com.bloxbean.cardano.client.account.Account;
import com.bloxbean.cardano.client.api.TransactionProcessor;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import lombok.SneakyThrows;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;

/**
 * The era QuickTx builds in: from the protocol parameters' major version unless set explicitly.
 */
class QuickTxBuildEraTest extends QuickTxBaseTest {
    @Mock
    private UtxoSupplier utxoSupplier;
    @Mock
    private TransactionProcessor transactionProcessor;

    private final Account account = new Account();
    private final String address = account.baseAddress();

    private ProtocolParams conwayParams;
    private ProtocolParams dijkstraParams;

    @BeforeEach
    @SneakyThrows
    void setup() {
        MockitoAnnotations.openMocks(this);
        protocolParamJsonFile = "protocol-params.json";
        conwayParams = (ProtocolParams) loadObjectFromJson("protocol-parameters", ProtocolParams.class);
        conwayParams.setProtocolMajorVer(10);
        dijkstraParams = (ProtocolParams) loadObjectFromJson("protocol-parameters", ProtocolParams.class);
        dijkstraParams.setProtocolMajorVer(12);

        given(utxoSupplier.getPage(eq(address), anyInt(), any(), any())).willReturn(
                List.of(
                        Utxo.builder()
                                .address(address)
                                .txHash("5c6e2d88f7eeff25871e3572fdb994df65170aa406b211652537ee0c2c360a3f")
                                .outputIndex(0)
                                .amount(List.of(Amount.ada(50)))
                                .build()
                )
        );
    }

    private QuickTxBuilder builder(ProtocolParams pp) {
        return new QuickTxBuilder(utxoSupplier, () -> pp, transactionProcessor);
    }

    @Test
    void resolveBuildEra_fromProtocolVersion() {
        assertThat(QuickTxBuilder.resolveBuildEra(null, conwayParams)).isNull(); // default (Conway) format
        assertThat(QuickTxBuilder.resolveBuildEra(null, dijkstraParams)).isEqualTo(Era.Dijkstra);
        assertThat(QuickTxBuilder.resolveBuildEra(null, null)).isNull();
        assertThat(QuickTxBuilder.resolveBuildEra(null, new ProtocolParams())).isNull();
    }

    @Test
    void resolveBuildEra_explicitEraWins() {
        assertThat(QuickTxBuilder.resolveBuildEra(Era.Conway, dijkstraParams)).isEqualTo(Era.Conway);
        assertThat(QuickTxBuilder.resolveBuildEra(Era.Dijkstra, conwayParams)).isEqualTo(Era.Dijkstra);
    }

    @Test
    @SneakyThrows
    void payment_pv12_buildsDijkstraForm() {
        Tx tx = new Tx().payToAddress(new Account().baseAddress(), Amount.ada(5)).from(address);

        Transaction transaction = builder(dijkstraParams).compose(tx).build();

        assertThat(transaction.getEra()).isEqualTo(Era.Dijkstra);
        Array array = (Array) CborSerializationUtil.deserialize(transaction.serialize());
        assertThat(array.getDataItems()).hasSize(3);
    }

    @Test
    @SneakyThrows
    void payment_pv10_keepsDefaultConwayForm() {
        Tx tx = new Tx().payToAddress(new Account().baseAddress(), Amount.ada(5)).from(address);

        Transaction transaction = builder(conwayParams).compose(tx).build();

        assertThat(transaction.getEra()).isNull();
        Array array = (Array) CborSerializationUtil.deserialize(transaction.serialize());
        assertThat(array.getDataItems()).hasSize(4);
    }

}
