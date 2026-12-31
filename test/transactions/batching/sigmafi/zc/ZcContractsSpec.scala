package transactions.batching.sigmafi.zc

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}

/**
 * The pinned ZC trees against Sigma-Finance-V2's published reference at the pinned commit. Every value below is
 * copied from its `docs/ZC_STANDARD_REFERENCE.md` and `docs/ZC_SERIES_POOLS_REFERENCE.md`; a repin copies the two new
 * `contracts.tsv` files and these tables together. A tree that moves without its literal moving is a contract this client would mistake for another.
 */
class ZcContractsSpec extends AnyFlatSpec with Matchers {

  import ZcMarket._

  private val trees: Seq[(ZcKind, Option[ZcMarket], String, String)] = Seq(
    (ZcKind.BondVault, None, "9984d3ed6bc7db76b2984c30df859042bf547443db48da311f67b4d2668a86bd", "9c1d9836aea900562245028e6310eeb9f75ad82e71a5fea1ebfbf34bf6a334ce"),
    (ZcKind.FractionalVault, None, "e8ce3addceae0f0f9f6dfb9fd728e04e3313fad9461206eaa1c928e30a2a2f2a", "ff5d610814ac7889da8a459870e2db0293f4a68a9c0121a54b62544c56a70b8c"),
    (ZcKind.FractionalMint, None, "17f83aca3922b8d6b41508f67d1b3b7291117967c08b37f5837d17c866b0b534", "cc9d33a407ff6c684e451d1268c71954529d4dc629fa96338ec23d7aa514180e"),
    (ZcKind.DutchAuctionVault, None, "bfe5f9abeab999a9a3ca0e9e3993e27bda301f203fe7ac3a6239dd0e323f02c1", "a211f3b9c8712f87e32e5c497a7297e6600f071f83176c20b9a294b0e29ca4b2"),
    (ZcKind.WrapVault, None, "181c3ac1ff619d82515c5af3dc93af5360e0ef30e4abab95406537b8d4d38177", "80cb3ac721bcd186fa72dc029feefd8daa76a60a44078f24f8623776554237d0"),
    (ZcKind.WrapMint, None, "1868c26dbca23d19f11cabe09da497a45fd08ed101bfe755bf81c996256edd2e", "c5a6e924c3b24d5eae793d3502afd948391d683a0f70c0d7691dc2d6654b0d89"),
    (ZcKind.Bond, Some(Erg), "5c01d86bcbbad0e674cedd61d81ba8501d4e40a3c57f4dfcc5110d25fcdfac99", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Erg), "c94aed28f13c1ab0acb98d3114475eb896c4e42c2740d6e23f83702e27228ca7", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.LendOffer, Some(Erg), "b4fd09ab714f9c54395bfbd486d3230f3a6c7f722b9cb08359a5980d09541a74", "173fdd0dee20f99bfe3c051fc78e8d89b0660f532ef725b828852d00b3239816"),
    (ZcKind.SaleOrder, Some(Erg), "43d3686540b9b035cdbe69ebda5801f3bd901dd9dd610bfd34cd2d82971afd3c", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.PricedAsk, Some(Erg), "69d6e862ab5da0e9c4a8cea43d9b1a51c9c155ee6232d275f930c14a5a83afa9", "de5e21da449bdae1bb7877f60e5bf5bc97688be582e7b257c9b17c6a760d8c09"),
    (ZcKind.DutchAuctionMint, Some(Erg), "c3bbd78eef714daa5ed3881b962a17687511032e451f3e5e34d89d9817405f1d", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.PricedOrder, Some(Erg), "749dde1e3a45131afe51550ba1cff7475e68cc89ceac1bf3f1318ee741847dee", "035b251b52bdacc8ca51f5585829abb1b7b42f7e0fd57c808cc25df76ad822bc"),
    (ZcKind.LotAuction, Some(Erg), "56d17471c582e0beefb2f09ebd9131f01106ada81635677712229a7566be5760", "867a9b8bb696a7d6e3ac28c66c3f0bac1fed14a9cacdd7319d024a59c3b81818"),
    (ZcKind.Bond, Some(SigUsd), "fbbd6036bf37de6a14e2d429a409ba438f30df836dc4ff825e688ee41769d33b", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(SigUsd), "8045498485f7f0245834615c6703372b9f41b499f5ce9a907bd20c6f0b7177b7", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.LendOffer, Some(SigUsd), "a6941a6ae8f06476c5e16c38527a1e24b527434c603c41555dac597722a7a3c1", "173fdd0dee20f99bfe3c051fc78e8d89b0660f532ef725b828852d00b3239816"),
    (ZcKind.SaleOrder, Some(SigUsd), "693a0ff4b7ba0b667583cd92fe889717d9063297ff74b3d7621c3e051fe03bb7", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.PricedAsk, Some(SigUsd), "bc9041047432184f30d9b633b22eb922c17a912ce7329d896d17937ca191af7d", "de5e21da449bdae1bb7877f60e5bf5bc97688be582e7b257c9b17c6a760d8c09"),
    (ZcKind.DutchAuctionMint, Some(SigUsd), "61c61fbb41677b9496f6e3794115ebec1ede62faaa154dd96a39705d28413bfd", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.PricedOrder, Some(SigUsd), "d47f8724999ec061c823a74e719ae3b273eb41bfb914d19dfb238c9003bc983e", "035b251b52bdacc8ca51f5585829abb1b7b42f7e0fd57c808cc25df76ad822bc"),
    (ZcKind.LotAuction, Some(SigUsd), "af502052e32490fe96c24a783e5efefb0b25f3dca21aad213cbef62b6098eff2", "867a9b8bb696a7d6e3ac28c66c3f0bac1fed14a9cacdd7319d024a59c3b81818"),
    (ZcKind.Bond, Some(Rsn), "a717ef4a1c3fb49a3a2f1f738bd16bade6ee58c35b3da3ff2992086df9c6bd9a", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Rsn), "72edb3c9c980ae08ebb1ac09677cbf66367bb07a3af1020c8ada1d3d48116499", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Rsn), "9856bccb8e2ca34af8665555ca11638068cdbee364b7faed2d11b91e7d128d6b", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Rsn), "4dc78f8b3ebb6f910038c5a18da8700024807e1d23007c9df4f10980eda139d4", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Lit), "830bfe8e0f47ba5c74e4e0fd139e4b9cbc443f9a3eacc670ac494dd4d3ec6412", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Lit), "a2daabaacca965b3e1c86ec11a647a18ee0e273c97f6918023520f9dcd6a7a56", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Lit), "92fabb06b97693a752025df43a71fc1d2128e57ea1ea75686f4f328da27971ad", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Lit), "f6e0b5740d6d442423501a59684767b857051128f6c65ea7abacc16ef97d7c87", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Cypx), "74e6e48190f104e468a2914fa32e0d7411239bef11465e52656873cb90d51f32", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Cypx), "dd4e4333d86550f66a08d930cf069741a4f13d3254b45d817f75cb201d83a77a", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Cypx), "337bb34ae863791851b8fb749a567944503dc7ebd19b67f1a20bc89b7f0a0f9f", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Cypx), "dfbc291353666792a743ae070e6f929291dc786f90b5d37da51e5bf6952912ec", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(SigRsv), "ac19442055aa17791b1bbc57677c80fb0bba2c058a59d66e5941165d44f316f6", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(SigRsv), "6344bbbf2db4a2cc4de46832e3c6f803dcbff8d7dcc7b4fa58f795c068c610e1", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(SigRsv), "df11bc317443db8d253b39e18554c0c6050c43ba35cb816f45781d1f4f84d3b2", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(SigRsv), "aaa36299f906108c6a8e16a6ac60df5ba6eda42888447d0066f0e91d482001d3", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(RsBtc), "9a98686bb2fcffc2f0eaf50c9a3cdd292ad4a4714e094f6212d680d026f12656", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(RsBtc), "dc1464b8c4fe9930202064a5cdbb4e07a1690b9ba9a365d84d292b4fdbee525e", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(RsBtc), "ab86f68ea091ef07c2bd2b727eae1be72c5d26ba2d338c8648f4957a1d622192", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(RsBtc), "34eabb62037d87c6427b5d6846ed83b02fad3f79a3ac18bacc8d01fbf02c916a", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(RsFiro), "47311943d4c082610a5e5404d99bed4fba696920e9151a21a4b6f17dc6ba2d0f", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(RsFiro), "91442d2db8a89c07e97392db47b3c3c3defcddc9c7b861c4e45fda0d9acba8aa", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(RsFiro), "1bf97936a94b3145c0c4418e04d2fb4f090bfcd2749a411786fdb6c849aeb7f9", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(RsFiro), "9e4e6007d6c20bab00e5689e04a047809d6adc8baeaaa7bfe1bf908cdd6674a1", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(RsAda), "f8ea423085c485faab8fa64a3ee8163e56201fdb1b3697b5809543d8261fe922", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(RsAda), "f1b0c1c3f18c521cb023372b42362951cce990d7cb51770fdc02b88381998b19", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(RsAda), "d3c5f9550ad63714a25eebefe82ecbefeb218c5186587dbf5d11f9c8a867dd4f", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(RsAda), "ba019573552aa674e6e44dc78be6535d7ec4d56808b64ef1ed6ab9a35f36709d", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Hns), "1130c36a18b2cc2af1ff6fe3e43dbd5235e78d2a165f2b62e138d1f0108996be", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Hns), "6b2e0b09ecdf7a7b629213bcf90141f2b8376d268960e9fda73b5769185bf3c5", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Hns), "5abe6fa0bcd255da1678b4e7ee0c06ceb6592f1dc70bc8b04d47fc4f5b272135", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Hns), "8af846bc3f4196fc4b891549bd35af7111ec5092a0292fe31d8571c63d63b67c", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Meow), "bd17936c5180ded616c3ecaad7f2828815adc787e3a948f99f8ca6144954a455", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Meow), "f53503d0b9a5c650a4b52dc99e208107b0868b66dd0a1faf2de54eed24f0e26d", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Meow), "ee31481aae73f9667754fbf929227f967899cef61f7d00aebfe58e0c359c1be5", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Meow), "9b57ad3b447da44beca4d862e54f5e999bd2702859a09917a36a9f180dae5a96", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Quacks), "31fb1b0934b09e89140ba831fdbe89c720003ce32526c7cfb47e5b597d1b41b7", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Quacks), "2b57c61c0016cf39fe87694ade661880e3031a973174b4f7df0a722f7d324d28", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Quacks), "e1992835c85a296eadc0a3c6afe352ed6762cc647bc432e4bc126c1f4f579994", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Quacks), "adfd53dd1dcf0930d9e6bda191c52b9d7c6af129e32dc82f5d51df3e5e013b74", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.SeriesMint, Some(Erg), "1db7f318ec26d8d2504a70dc0332d8f259dd1ae23e2f15158564716e99d3f761", "322277299d54700bfc2e663e7e61c3f0a687d397ab8ed30ef796fe5195ed2fc3"),
    (ZcKind.SeriesPool, Some(Erg), "c844e1edd27476e593e3d7d47d3b1b9cacea579166835afc78c2e796d7f49f00", "6041e7c35ca03d67c0ebc5badd40b1997eebcd8e2635699141e96e0c5087d7fa"),
    (ZcKind.SeriesSlot, Some(Erg), "b3e0cda16d5d6ab3cae9a6a644b87b93ca842246df248fe9df53ff48e493dfba", "058b743aead33e72e49c8027d11eb1ed726a1395c07a870b32ef4b0d21cf998f"),
    (ZcKind.SeriesIntent, Some(Erg), "4bb36ad65076795f14e669c7276ad6baab2ebce423ed92ded31b9552e8f49d13", "34f385ca4ffdbc261e9afc3a4454c721d92fba3683ee0d6c22589cb5be676d94"),
    (ZcKind.SeriesProtected, Some(Erg), "42e990a0d8682edd8e3d74f4ae4e7f3fe7991f5e35d162ae49ee82b7cd6a8050", "e23b591d462ad3e6d8320c2d494df66ce34f2b8632c37b89b4129e0a5b05d4a5"),
    (ZcKind.SeriesMint, Some(SigUsd), "586783ef06a16d7a27a566b709b03a6f8722a596e2e1ec611e848ba349bacf7f", "322277299d54700bfc2e663e7e61c3f0a687d397ab8ed30ef796fe5195ed2fc3"),
    (ZcKind.SeriesPool, Some(SigUsd), "f60a5f321b3f095a0c7d41e4af5f864ec8d57ff769a4ea00678f75ff03516471", "6041e7c35ca03d67c0ebc5badd40b1997eebcd8e2635699141e96e0c5087d7fa"),
    (ZcKind.SeriesSlot, Some(SigUsd), "18acfbf7e5212419f5cf5ed8c6841d0101e40a0bc7210daea7b12c5284c022ad", "058b743aead33e72e49c8027d11eb1ed726a1395c07a870b32ef4b0d21cf998f"),
    (ZcKind.SeriesIntent, Some(SigUsd), "774c8ee0e631a7b8fe3512f15b59006ae2ec480db7727fd2c5ceab7764e68569", "34f385ca4ffdbc261e9afc3a4454c721d92fba3683ee0d6c22589cb5be676d94"),
    (ZcKind.SeriesProtected, Some(SigUsd), "5ee9d4d5371cb90c5a7941b1da2084dd21e90c04b69b5827b86f96f621274bcc", "e23b591d462ad3e6d8320c2d494df66ce34f2b8632c37b89b4129e0a5b05d4a5"))

  private val expressions: Seq[(ZcExpression, Option[ZcMarket], String)] = Seq(
    (ZcExpression.VaultSale, None, "63203ea38b752b27c2c731a1b93c2e76c778313d6f7f2c6d261f6190baf81f6e"),
    (ZcExpression.AuctionLiquidation, None, "09d0b2d15bc8211297773bc5a1d48fb4347de3f3ca1076d959995ce8fa4bdbf8"),
    (ZcExpression.OracleLiquidation, None, "7d8660f30951e1a8c88c9f6670b0358e7b4b9861301e1493c8a7b905690404de"),
    (ZcExpression.CollateralPolicy, Some(Erg), "8c0637c4a2a847cb76be601f256575f4fdfa066b1cd95fbdd9affa1884967498"),
    (ZcExpression.FillGuard, Some(Erg), "ec271fdf4ba21aac5fa69cf39ddd4d84b3956b972b555cd4cdecb5ef111577d2"),
    (ZcExpression.YieldOrderPricing, Some(Erg), "b801b8bb90eee4d58d64810d77e25489e0f44d0a3dc4acfa2d17dd08c6dbb358"),
    (ZcExpression.YieldAskPricing, Some(Erg), "64f1c4ef26c4bdba569c3c1cb9aac9f49c1f0de45ae83a11e26abf8ae8366979"),
    (ZcExpression.GuardedYieldPricing, Some(Erg), "457ea776b5603c04bc4d704e31e4e8fde751eb74edb2bf7c78eaabba8ca0276f"),
    (ZcExpression.CurveOrderPricing, Some(Erg), "f36ac43bdb81abe069be8193ad660f43164f35aec6decefeb3e86ae010000cd8"),
    (ZcExpression.CollateralPolicy, Some(SigUsd), "0a4f6379485d3316ba5e6a09479f924744484f4d383aa06ea01b7894fa0898a4"),
    (ZcExpression.FillGuard, Some(SigUsd), "8ad1f2f6f7e323b27cd473d9cc939dabc2db99d03eec8e6c2a2efad349fd357d"),
    (ZcExpression.YieldOrderPricing, Some(SigUsd), "4d81f91815c84dcff9cc7df95c29dcf62318fdeb9254095b20771fd1b9825f3d"),
    (ZcExpression.YieldAskPricing, Some(SigUsd), "7acfdff76c8ad964a9d8032e1bd6bef363f69359fce3874acb63e64054804cac"),
    (ZcExpression.GuardedYieldPricing, Some(SigUsd), "45e184fddc48df6d37aa57e208cfc4eba4ac037012ebcfe48b77c471e842860b"),
    (ZcExpression.CurveOrderPricing, Some(SigUsd), "4e806088778d56053696aabd334d698b78c147bc9cff6d3b52f2df2a6e883b28"),
    (ZcExpression.SeriesFillPrimary, Some(Erg), "533f8e33faf8cb8499867d19ca8890ebc564f3dbe3f0d3df09498d7e2b537214"),
    (ZcExpression.SeriesBuySecondary, Some(Erg), "80db694404cb588c725248a4b3799bbde7a8f59cd99c4c68c1f649c501bb83e2"),
    (ZcExpression.SeriesDepositRedeem, Some(Erg), "7d4aa025d78af0006e3b82ee98e890995481eb3925774533f4d66c60c1037192"),
    (ZcExpression.SeriesSweepSlots, Some(Erg), "eba08df4bbfe2c22ca0d8cecef561f2d4ab45ed9ac67b48018a719c9282545a7"),
    (ZcExpression.SeriesRefresh, Some(Erg), "aa0b14eff80e2d487b9a14b233b32797554d56a9edb6b266654eb93d386ee211"),
    (ZcExpression.SeriesRefillErg, Some(Erg), "92bb0344b620c881c1fe2d2b9453b322f556867b2c38c6a65d301d6c43673dfd"),
    (ZcExpression.SeriesRenew, Some(Erg), "b8f5c5042b2f83ccef1a17ef08cf7ce6721f383076bee13302bc764866cadbce"),
    (ZcExpression.SeriesCurvePricing, Some(Erg), "fdf14cf82600f03f94d56cc7b9984d0b470b7cf1c4ad3d7718ac7aedb2d4dc3e"),
    (ZcExpression.SeriesAuctionSettlement, Some(Erg), "f1878ecf349303764fd53f46ce5b9e3190d9c805e5cacf2df29a3c5db07f4d13"),
    (ZcExpression.SeriesUnitClaim, Some(Erg), "e705eae2db6ff61d50358ddd4d187a1bf015f93628475247648c73e437919e8f"),
    (ZcExpression.SeriesFillPrimary, Some(SigUsd), "fbebdea54000e01e55845512dc0446ba6b5325d4ccfe2eb628ba770186b9b08f"),
    (ZcExpression.SeriesBuySecondary, Some(SigUsd), "9dbd0b17a2cc44583b237110e425173ba2a1698d2bddec1e3fc528aea9fd739e"),
    (ZcExpression.SeriesDepositRedeem, Some(SigUsd), "0ae074cc2ae725762ea92b3c8748c5589cd68a2d9a108a5cb4c2b16d1253168d"),
    (ZcExpression.SeriesSweepSlots, Some(SigUsd), "5478f965fbe177441b13223455df0ff02bccec33697eb2ba87d50cf6db8b8a07"),
    (ZcExpression.SeriesRefresh, Some(SigUsd), "aa0b14eff80e2d487b9a14b233b32797554d56a9edb6b266654eb93d386ee211"),
    (ZcExpression.SeriesRefillErg, Some(SigUsd), "92bb0344b620c881c1fe2d2b9453b322f556867b2c38c6a65d301d6c43673dfd"),
    (ZcExpression.SeriesRenew, Some(SigUsd), "2064c28c1afbc180cd7762ae9fa184f050033e05845e268a8cd93f1c3fb0f561"),
    (ZcExpression.SeriesCurvePricing, Some(SigUsd), "31466cb7076eb6213133074fc52d40ad4bb4b5eb340752d3c78f8896848caf7e"),
    (ZcExpression.SeriesAuctionSettlement, Some(SigUsd), "f331ee1a4de901fee971d2f54dd73f60eb9dac7dd149043e02f744d79087b9ae"),
    (ZcExpression.SeriesUnitClaim, Some(SigUsd), "f30f897a5c04bcc98de2375cfe8b339770787a2ddd1d0b416c689c9938a5de2f"))

  "The pinned ZC set" should "hold exactly the reference's 72 box contracts and 35 expressions" in {
    ZcContracts.scripts.map(s => (s.kind, s.market)) should contain theSameElementsAs trees.map(t => (t._1, t._2))
    ZcContracts.scripts should have size 72
    ZcContracts.expressions.map(e => (e.expression, e.market)) should contain theSameElementsAs expressions.map(e => (e._1, e._2))
    ZcContracts.expressions should have size 35
  }

  it should "find every box contract with one scan per template, the bond vault of clients up to 1.1.1 by its own" in {
    ZcContracts.templates should have size 20
    ZcContracts.templates.map(_._2).distinct should have size 20
    (ZcContracts.scripts :+ ZcContracts.earlierVault).foreach(s => ZcContracts.templates should contain(s.kind -> s.templateHash))
  }

  it should "refuse a contract or expression a market without an oracle does not have" in {
    ZcMarket.all should have size 12
    ZcMarket.withOracle shouldBe Seq(Erg, SigUsd)
    ZcMarket.tokenMarkets.foreach { m =>
      Seq(ZcKind.Bond, ZcKind.Order, ZcKind.SaleOrder, ZcKind.DutchAuctionMint).foreach(k => ZcContracts.script(k, Some(m)).market shouldBe Some(m))
      Seq(ZcKind.LendOffer, ZcKind.PricedOrder, ZcKind.PricedAsk, ZcKind.LotAuction, ZcKind.SeriesPool).foreach { k =>
        the[NoSuchElementException] thrownBy ZcContracts.script(k, Some(m)) should have message
          s"$m has no price oracle, so its market has no ${k.name}"
      }
      a[NoSuchElementException] should be thrownBy ZcContracts.expression(ZcExpression.FillGuard, Some(m))
      // Shared by every market
      ZcContracts.expression(ZcExpression.AuctionLiquidation, Some(m)) shouldBe ZcContracts.expression(ZcExpression.AuctionLiquidation, None)
    }
  }

  it should "give every box contract the reference's tree hash and template hash" in {
    trees.foreach { case (kind, market, treeHash, templateHash) =>
      val s = ZcContracts.script(kind, market)
      withClue(s.label) {
        s.treeHash shouldBe treeHash
        s.templateHash shouldBe templateHash
      }
    }
  }

  it should "give every expression the reference's hash, and find it again by that hash" in {
    expressions.foreach { case (e, market, hash) =>
      withClue(ZcContracts.expression(e, market).label) {
        ZcContracts.expression(e, market).hash shouldBe hash
        // `Refresh` and `RefillErg` are the same bytes in both markets
        ZcContracts.expressionByHash(hash).map(_.expression) shouldBe Some(e)
      }
    }
  }

  it should "give each market its own unit rule, which a check that markets share a template must leave out" in {
    val Seq(erg, sigUsd) = ZcMarket.withOracle.map(m => ZcContracts.expression(ZcExpression.SeriesUnitClaim, Some(m)))
    erg.hash should not be sigUsd.hash
    erg.bytes.length should not be sigUsd.bytes.length
    ZcContracts.templates.map(_._1.name) should not contain ZcExpression.SeriesUnitClaim.name
  }

  "The bond vault of clients up to 1.1.1" should "still be read, and never made or taken for the one that sells" in {
    val old = ZcContracts.earlierVault
    old.treeHash shouldBe "cb57a165ecf3965c5f1b5efe152d03b71e4d3b29f86dc06f669024bc23a62230"
    (old.kind, old.earlier, ZcContracts.classify(old.ergoTreeHex)) shouldBe ((ZcKind.BondVault, true, Some(old)))
    val now = ZcContracts.script(ZcKind.BondVault, None)
    (now.earlier, now.treeHash == old.treeHash) shouldBe ((false, false))
    ZcContracts.scripts should not contain old
  }

  "classify" should "name each box contract by its exact tree, in either case" in {
    ZcContracts.scripts.foreach { s =>
      ZcContracts.classify(s.ergoTreeHex) shouldBe Some(s)
      ZcContracts.classify(s.ergoTreeHex.toUpperCase) shouldBe Some(s)
    }
  }

  it should "not take a box of the contracts pinned before for one of these" in {
    // Lend offer and bond trees of Sigma-Finance-V2 4790a7d, by their first bytes: other contracts, other lengths
    ZcContracts.scripts.map(_.ergoTreeHex.take(16)) should contain noneOf ("1bfe1183010e000e", "1bf60b390e00040e", "1bed1182010e000e")
    // The lend offers of dae921a, whose R6 is 32 bytes shorter
    ZcContracts.scripts.map(_.ergoTreeHex.take(16)) should contain noneOf ("1bf0128a010e000e", "1b90138a010e2003")
  }

  it should "refuse a P2PK tree and a tree one byte off a contract" in {
    ZcContracts.classify(ZcFixtures.party(1)) shouldBe None
    val bond = ZcContracts.script(ZcKind.Bond, Some(Erg)).ergoTreeHex
    // Same length, one constant byte changed: the length check passes and the exact match must not
    val forged = bond.take(bond.length - 2) + (if (bond.endsWith("00")) "01" else "00")
    ZcContracts.classify(forged) shouldBe None
    ZcContracts.classify(bond + "00") shouldBe None
  }
}
