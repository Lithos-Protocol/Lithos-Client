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
    (ZcKind.BondVault, None, "cb57a165ecf3965c5f1b5efe152d03b71e4d3b29f86dc06f669024bc23a62230", "bf0e24eba9bf9fd6b18fd917fbd2da9c2bebda32de99ff3d9da5edb366e64686"),
    (ZcKind.FractionalVault, None, "99e345c208d09a5fd47fa19ac84085172843faf19ae277d48db581b2655d63a1", "ff5d610814ac7889da8a459870e2db0293f4a68a9c0121a54b62544c56a70b8c"),
    (ZcKind.FractionalMint, None, "1ca35e6ee5edd577531b5cb3c30deb8a79d254d182a048dc7a1ec6be2f24ed6d", "cc9d33a407ff6c684e451d1268c71954529d4dc629fa96338ec23d7aa514180e"),
    (ZcKind.DutchAuctionVault, None, "2f4b1c4829aeb6eca8a44e19a8487dabb71bde3f2951792d3a0523da9de24758", "9b8e741e1454a5b14106e23707dbacb0393f3d1e92c8b4f54a6c73dff7a492f2"),
    (ZcKind.WrapVault, None, "181c3ac1ff619d82515c5af3dc93af5360e0ef30e4abab95406537b8d4d38177", "80cb3ac721bcd186fa72dc029feefd8daa76a60a44078f24f8623776554237d0"),
    (ZcKind.WrapMint, None, "1868c26dbca23d19f11cabe09da497a45fd08ed101bfe755bf81c996256edd2e", "c5a6e924c3b24d5eae793d3502afd948391d683a0f70c0d7691dc2d6654b0d89"),
    (ZcKind.Bond, Some(Erg), "5659b009fe5082d30fb6c61d51a0082e1245d57b01a3d5b6f4e78e3c243d460c", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Erg), "9111191db602785cd428c6e68c549ac4f6a10ea9240a909fb9882e030aeb93b0", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.LendOffer, Some(Erg), "91bc2d2d688d951461814ea9df32de0bb5d62920b3aba30df768c2dc0153386c", "a97c39335402bde6fc8a2c89a90b900512e716401f1bde233178185eab3e5e34"),
    (ZcKind.SaleOrder, Some(Erg), "43d3686540b9b035cdbe69ebda5801f3bd901dd9dd610bfd34cd2d82971afd3c", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.PricedAsk, Some(Erg), "69d6e862ab5da0e9c4a8cea43d9b1a51c9c155ee6232d275f930c14a5a83afa9", "de5e21da449bdae1bb7877f60e5bf5bc97688be582e7b257c9b17c6a760d8c09"),
    (ZcKind.DutchAuctionMint, Some(Erg), "fd109b6787b17118220377b6e000aa4528167f605ce074ee16689c6a3ada96ae", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.PricedOrder, Some(Erg), "c466babceca952b23e966157c86aa13c8c23fda0b1acd27f7941390455b8690e", "035b251b52bdacc8ca51f5585829abb1b7b42f7e0fd57c808cc25df76ad822bc"),
    (ZcKind.LotAuction, Some(Erg), "56d17471c582e0beefb2f09ebd9131f01106ada81635677712229a7566be5760", "867a9b8bb696a7d6e3ac28c66c3f0bac1fed14a9cacdd7319d024a59c3b81818"),
    (ZcKind.Bond, Some(SigUsd), "82db4c4516695c03f083205ec1cf2f3983a60f8176ad60c7122227217856068a", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(SigUsd), "18a8521efbfeba9a254a2513e09ac355e55c057b0f64767cf1846fceb39020d2", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.LendOffer, Some(SigUsd), "c0c9d0c41274bd1f82a4d6577fa4dd142b75c51248422df1a784a643edd65d8d", "a97c39335402bde6fc8a2c89a90b900512e716401f1bde233178185eab3e5e34"),
    (ZcKind.SaleOrder, Some(SigUsd), "693a0ff4b7ba0b667583cd92fe889717d9063297ff74b3d7621c3e051fe03bb7", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.PricedAsk, Some(SigUsd), "bc9041047432184f30d9b633b22eb922c17a912ce7329d896d17937ca191af7d", "de5e21da449bdae1bb7877f60e5bf5bc97688be582e7b257c9b17c6a760d8c09"),
    (ZcKind.DutchAuctionMint, Some(SigUsd), "9c3e76428a6ede0769afe7aa5bcebbef8ea71bd422e0ea624cc3c7597920c658", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.PricedOrder, Some(SigUsd), "0e781c6ad414057a87019f83260c230daab5cad326ee274f13be9b61c321e187", "035b251b52bdacc8ca51f5585829abb1b7b42f7e0fd57c808cc25df76ad822bc"),
    (ZcKind.LotAuction, Some(SigUsd), "af502052e32490fe96c24a783e5efefb0b25f3dca21aad213cbef62b6098eff2", "867a9b8bb696a7d6e3ac28c66c3f0bac1fed14a9cacdd7319d024a59c3b81818"),
    (ZcKind.Bond, Some(Rsn), "3178984fbf69f0e39055e748bac437fbb24d1d70217193d381d322a37c43c323", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Rsn), "ef3ffef9fdd7d36fb9e1886ee7c3a1d1650603b5c1aab70d237d8967dbc27d59", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Rsn), "9856bccb8e2ca34af8665555ca11638068cdbee364b7faed2d11b91e7d128d6b", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Rsn), "6a41e5e0e14add871f125cbb069effb118abee6d9c4f25ab783ca64693a088bf", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Lit), "824567b42cd114fa44c668b43f135c6dd23ab031271c2f6a300691bccf1e72a0", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Lit), "26f9901e2bcf5dc3ffe9db67f41b390cb6ab72bae347c3a45a4ff3656013f687", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Lit), "92fabb06b97693a752025df43a71fc1d2128e57ea1ea75686f4f328da27971ad", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Lit), "b171c7a162889c79376c1b99f07ca2d32bf7feabf89a9804794cbc31d3570201", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Cypx), "dd02e41373e374f8a2e1dc9a35849f6243658c88b6f5ad3e10ecf8e6efc6e038", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Cypx), "d4faf3e18702c3817d58c12c2e2c6411b2ffd91b1a268eaf372302e67425cd47", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Cypx), "337bb34ae863791851b8fb749a567944503dc7ebd19b67f1a20bc89b7f0a0f9f", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Cypx), "40a5f05bc32fe4d217e89fa3ba4c2b3b1634dd47731e4fa3182c46bc3555f3b1", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(SigRsv), "8441fa7371fd9b9c5865c42feac3bcbda783cf808345d1acde546d7f27b7be7d", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(SigRsv), "d2169157022a9a4e22744a9ff1fb2e8dfe86f7306748cfe72c8bb3e05bbe4716", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(SigRsv), "df11bc317443db8d253b39e18554c0c6050c43ba35cb816f45781d1f4f84d3b2", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(SigRsv), "f3abdd6f85cd136f3d1b3f83796ff7c2dcef1189b1299ae72eaabab29403a1b4", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(RsBtc), "f367fdfaf557817d800a1ed818825d6e79754f94aaccc202a1634f300bbe4ab5", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(RsBtc), "1bfc9a1f93b2d3a8c38a837ddfd55e5c01f67c49d0dcc18c4350c3a9f3b33741", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(RsBtc), "ab86f68ea091ef07c2bd2b727eae1be72c5d26ba2d338c8648f4957a1d622192", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(RsBtc), "4e83dc70e53b0f9f0bc9cc0dc7964bdb21c9217fea594c54da257f13d7e8027e", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(RsFiro), "b8ce4b18252970bdb1a7d7dfe995ce0d3d6cd72def8ba29a9c029cfead3783ed", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(RsFiro), "41a55eaaf811c79244844e09b61e93d99865f0e348841a6cda8741a0c63dab6f", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(RsFiro), "1bf97936a94b3145c0c4418e04d2fb4f090bfcd2749a411786fdb6c849aeb7f9", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(RsFiro), "c3e06556f0d6e86fe3dbce6aa609e68db6981f357d260856fb4c5224db3e73bd", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(RsAda), "2d3cc561cb81ceb4c888e88130fb38d34b11c876a00b00edf9f65cbfd18ec500", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(RsAda), "0d7d3b884ffaa11c874d62caaff749a1626a3fa104ff8a1e5a78aaf75c71ee7f", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(RsAda), "d3c5f9550ad63714a25eebefe82ecbefeb218c5186587dbf5d11f9c8a867dd4f", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(RsAda), "3f0c1cf179a9d30e5da54c68dedbc83453115612934151b235b8c24af8a96879", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Hns), "84ff3e0a4101ea3e0c62738b43065c05e18233b8583086a856aa9d6d818601d8", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Hns), "5fb646898344591d61e424fad73b0115e8b1a3a271a4077e89af44ee32322d44", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Hns), "5abe6fa0bcd255da1678b4e7ee0c06ceb6592f1dc70bc8b04d47fc4f5b272135", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Hns), "2bb19320d39e9b851b4a59f6e84b4aaf573dd8ed09742096de5b6924585450f5", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Meow), "c3549b4fba194c3a0adb2c41c34ba63dbc8ea6a72fc809ab33517dcb94ea1a1c", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Meow), "c76415c18314a1c4b1fffc3ba3d28413c34b4e9aa0fd575f6ae2de945839816b", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Meow), "ee31481aae73f9667754fbf929227f967899cef61f7d00aebfe58e0c359c1be5", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Meow), "bbdd3f32ed3a1574d1b27bded407c724d899c02b42426527a49cb90ec81203a6", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.Bond, Some(Quacks), "aca952e5b6918e26412a3ee4420a1d701058398af281bb677f747047cc36016e", "0347d43ddafff00a28118cf9e140643bc7bf7bee52e0c27cc10ecaf755491035"),
    (ZcKind.Order, Some(Quacks), "8703d14114bf6d0ba43505ffbb2f57a00a2542b43aa2772b4acae012d9e51497", "3372705fee341ad11e4c477dd00493a9dd2cc4b2d474b274bfa3ce118be06591"),
    (ZcKind.SaleOrder, Some(Quacks), "e1992835c85a296eadc0a3c6afe352ed6762cc647bc432e4bc126c1f4f579994", "effd19de7015961d57a7b1f8a092eec0e2a95172fccdd7a3296869d8296f1e40"),
    (ZcKind.DutchAuctionMint, Some(Quacks), "0dd5938502bf94ff5e69a0a4be526afa7e0b97397b1cf45177f7a75370ae9e3e", "9083cf7e060eb59f4c8ff56fdf1e291239cb14f9d1b15e98cd6514457e89276e"),
    (ZcKind.SeriesMint, Some(Erg), "1a8366b263a1425ef5d740289093817bb188eae7f43b29036b43c783c54edf8c", "e6ddd8b978a12f7568a50de48b45e32f6968d6bedf8afd149234073114a7588d"),
    (ZcKind.SeriesPool, Some(Erg), "ba4f19785f95e46c7736ae9a3d3cbb8fd09df434d9c9009a7fdc763f67103484", "7d12b06f20952dd62e71d493ba154d7b86bafa204e92a80ed2566994cd90afa0"),
    (ZcKind.SeriesSlot, Some(Erg), "13a6f6b01d2d56f399715973edeaac8fdf06dee421280ae4e0fda746f9c09a76", "1865a03c33b8b9f8c386480eb4cd735c47804a493ee44c33be35677631cb3e7a"),
    (ZcKind.SeriesIntent, Some(Erg), "60e6bfc51899ad4abf4c21e5a64c27d8cc0d6a44236cba0fdb5fe3a97ee43a5f", "34f385ca4ffdbc261e9afc3a4454c721d92fba3683ee0d6c22589cb5be676d94"),
    (ZcKind.SeriesProtected, Some(Erg), "daa9262409960e8d22c25e2f6417f498fffb2c07fb2c3abee900c0305f18a661", "b009c7c8d3d9033e63c0eb7d51290c30f3e4e624ed8ed3313c6b7d384d44f8b9"),
    (ZcKind.SeriesMint, Some(SigUsd), "81259eb99c73514004871a20926bd29e9ccad9b19cf9b526659afdcb8a4ad7c9", "e6ddd8b978a12f7568a50de48b45e32f6968d6bedf8afd149234073114a7588d"),
    (ZcKind.SeriesPool, Some(SigUsd), "2eb75c2207eabbf07390a8e314961bcfef348e12de73850bc06b40e5e4f4c3bf", "7d12b06f20952dd62e71d493ba154d7b86bafa204e92a80ed2566994cd90afa0"),
    (ZcKind.SeriesSlot, Some(SigUsd), "186fb7b2309ee62f2c9631ba3205951e78927bc4288e469f51a6f65d456dbfb8", "1865a03c33b8b9f8c386480eb4cd735c47804a493ee44c33be35677631cb3e7a"),
    (ZcKind.SeriesIntent, Some(SigUsd), "70c203ef5df2cbaeda4a289415c73a56793c5e327edd59f2602f7937f0d7e377", "34f385ca4ffdbc261e9afc3a4454c721d92fba3683ee0d6c22589cb5be676d94"),
    (ZcKind.SeriesProtected, Some(SigUsd), "74201a4d3738c5d377e4f5e517be69adb677fda8036f00d840446669f255de1b", "b009c7c8d3d9033e63c0eb7d51290c30f3e4e624ed8ed3313c6b7d384d44f8b9"))

  private val expressions: Seq[(ZcExpression, Option[ZcMarket], String)] = Seq(
    (ZcExpression.AuctionLiquidation, None, "91ccbd529a64ca916cd83f846bd9064616213bccf676281be7c50d33a03bef51"),
    (ZcExpression.OracleLiquidation, None, "05520da2efe8b248d8d99b8d1f6eddb9ecc68866b212516be889604f6d393019"),
    (ZcExpression.CollateralPolicy, Some(Erg), "2343e67d522c17d30960a293ff1e64abaa2a21af512092be35f52ed0c43879ab"),
    (ZcExpression.FillGuard, Some(Erg), "ec271fdf4ba21aac5fa69cf39ddd4d84b3956b972b555cd4cdecb5ef111577d2"),
    (ZcExpression.YieldOrderPricing, Some(Erg), "b801b8bb90eee4d58d64810d77e25489e0f44d0a3dc4acfa2d17dd08c6dbb358"),
    (ZcExpression.YieldAskPricing, Some(Erg), "80d7d5f3ccde5ad6e6653e501bf2f20e012d76d7dbdc79accb4b6a4f29f3403a"),
    (ZcExpression.GuardedYieldPricing, Some(Erg), "688f5687c8f89002bce4c439edb26f198edf6db73caa0e23c5a470afb58df0f3"),
    (ZcExpression.CurveOrderPricing, Some(Erg), "f36ac43bdb81abe069be8193ad660f43164f35aec6decefeb3e86ae010000cd8"),
    (ZcExpression.CollateralPolicy, Some(SigUsd), "b6c5dc622dadc3879ecc250b6fcf05d2721549730369b6b61e40988d116a67ce"),
    (ZcExpression.FillGuard, Some(SigUsd), "8ad1f2f6f7e323b27cd473d9cc939dabc2db99d03eec8e6c2a2efad349fd357d"),
    (ZcExpression.YieldOrderPricing, Some(SigUsd), "4d81f91815c84dcff9cc7df95c29dcf62318fdeb9254095b20771fd1b9825f3d"),
    (ZcExpression.YieldAskPricing, Some(SigUsd), "3db4b2da77b72181ae0a87833cdef4f7f2a02b0af681e786809e95aef38f78d8"),
    (ZcExpression.GuardedYieldPricing, Some(SigUsd), "fb096f986a0e3c8e8b3f757de18bfc0683faa61ac2bc5eff2253f2798058c5af"),
    (ZcExpression.CurveOrderPricing, Some(SigUsd), "4e806088778d56053696aabd334d698b78c147bc9cff6d3b52f2df2a6e883b28"),
    (ZcExpression.SeriesFillPrimary, Some(Erg), "6bb47f60fac154c7b3239a6dcc105e048b4dc34361bb6334dd7c3090fbb61e4e"),
    (ZcExpression.SeriesBuySecondary, Some(Erg), "b7c19054ead6ac723971cafe3ef421028ce1db92147b2a799015e9bea3270fb6"),
    (ZcExpression.SeriesDepositRedeem, Some(Erg), "e81f659714d3ef730f1293251b79ea8b95dfdc5c5809f50c52f4be1490f2aedc"),
    (ZcExpression.SeriesSweepSlots, Some(Erg), "26d0b11bce46a5364b6d52b1086bd149c5f30a97d3df421f39dcb9d98d8fd607"),
    (ZcExpression.SeriesRefresh, Some(Erg), "aa0b14eff80e2d487b9a14b233b32797554d56a9edb6b266654eb93d386ee211"),
    (ZcExpression.SeriesRefillErg, Some(Erg), "92bb0344b620c881c1fe2d2b9453b322f556867b2c38c6a65d301d6c43673dfd"),
    (ZcExpression.SeriesCurvePricing, Some(Erg), "fdf14cf82600f03f94d56cc7b9984d0b470b7cf1c4ad3d7718ac7aedb2d4dc3e"),
    (ZcExpression.SeriesAuctionSettlement, Some(Erg), "faa39df8457249174792c5cb06b62ecbe0a4103b40cd2cc87c3b1f8e4a73eea1"),
    (ZcExpression.SeriesFillPrimary, Some(SigUsd), "9e245432b1d4b4c27ef0ebbfdc6cf427da47481fb8e1f40f52eb6001e7edf15d"),
    (ZcExpression.SeriesBuySecondary, Some(SigUsd), "217fd6d68f66d1a511af28b59ce94d26cbb567bcd1c93e4f6390ab3d3e4fc4cd"),
    (ZcExpression.SeriesDepositRedeem, Some(SigUsd), "d3ccf11e30c20bbb4059dd0a07188f4faa2aa2d5ba4a6f515fd942a0d53c28ea"),
    (ZcExpression.SeriesSweepSlots, Some(SigUsd), "8a202b8a5e054be8027f4385ec44c608ebf25ce17bd4ae5d49320d39d5cf3b2c"),
    (ZcExpression.SeriesRefresh, Some(SigUsd), "aa0b14eff80e2d487b9a14b233b32797554d56a9edb6b266654eb93d386ee211"),
    (ZcExpression.SeriesRefillErg, Some(SigUsd), "92bb0344b620c881c1fe2d2b9453b322f556867b2c38c6a65d301d6c43673dfd"),
    (ZcExpression.SeriesCurvePricing, Some(SigUsd), "31466cb7076eb6213133074fc52d40ad4bb4b5eb340752d3c78f8896848caf7e"),
    (ZcExpression.SeriesAuctionSettlement, Some(SigUsd), "ec81b29c0672b5b5d0b744187662481b86ba635007dd3f82c06115a0525885dd"))

  "The pinned ZC set" should "hold exactly the reference's 72 box contracts and 30 expressions" in {
    ZcContracts.scripts.map(s => (s.kind, s.market)) should contain theSameElementsAs trees.map(t => (t._1, t._2))
    ZcContracts.scripts should have size 72
    ZcContracts.expressions.map(e => (e.expression, e.market)) should contain theSameElementsAs expressions.map(e => (e._1, e._2))
    ZcContracts.expressions should have size 30
  }

  it should "find every box contract with one scan per template" in {
    ZcContracts.templates should have size 19
    ZcContracts.templates.map(_._2).distinct should have size 19
    ZcContracts.scripts.foreach(s => ZcContracts.templates.toMap.apply(s.kind) shouldBe s.templateHash)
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

  "classify" should "name each box contract by its exact tree, in either case" in {
    ZcContracts.scripts.foreach { s =>
      ZcContracts.classify(s.ergoTreeHex) shouldBe Some(s)
      ZcContracts.classify(s.ergoTreeHex.toUpperCase) shouldBe Some(s)
    }
  }

  it should "not take a box of the contracts pinned before for one of these" in {
    // Lend offer and bond trees of Sigma-Finance-V2 4790a7d, by their first bytes: other contracts, other lengths
    ZcContracts.scripts.map(_.ergoTreeHex.take(16)) should contain noneOf ("1bfe1183010e000e", "1bf60b390e00040e", "1bed1182010e000e")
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
