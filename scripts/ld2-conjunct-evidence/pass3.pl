#!/usr/bin/perl
# Revert one conjunct or client fix of the LithosDex V2 third audit in place.
#
# Usage: perl pass3.pl <repoRoot> <id>[+<id>...]
#
# Each replacement must occur exactly once in its file, or nothing is written. Line endings are
# normalized to LF on write.
use strict; use warnings;

my ($root, $ids) = @ARGV;
die "usage: pass3.pl <repoRoot> <id>[+<id>...]\n" unless $root && $ids;

my $res     = 'lithos-lib/src/main/resources/lithosdex';
my $frl     = "$res/LD2_FRLiquidity.ergo";
my $vault   = "$res/LD2_Vault.ergo";
my $stream  = "$res/LD2_StreamOrder.ergo";
my $logic   = "$res/LD2_SettlementLogic.ergo";
my $ext     = 'app/transactions/batching/lithosdex/LD2ExternalOrders.scala';
my $builder = 'lithos-lib/src/main/scala/lithosdex/v2/LD2SettlementBuilder.scala';

# id => [file, exact text, replacement, what it reverts]
my %reverts = (
  'P-lastRedeem' => [$frl, "val isLastRedeem = subOp == 1.toByte && SELF.tokens(provisionIndex)._2 == CONST_PROV_SUPPLY - 1L",
    "val isLastRedeem = false", 'the last provision redeem deletes the pool'],
  'P-closeErg' => [$frl, "      payoutBox.value.toBigInt >= closedErg &&\n", "      true &&\n",
    'the deletion payout holds all the ERG of the pool, vault and provision'],
  'P-closeX' => [$frl, "(xIsErg || xTokens(payoutBox) >= xTokens(SELF) + xTokens(closingVault)) &&", "true &&",
    'the deletion payout holds all the X tokens'],
  'P-closeY' => [$frl, "      yTokens(payoutBox) >= yTokens(SELF) + yTokens(closingVault)\n", "      true\n",
    'the deletion payout holds all the Y tokens'],
  'P-closeYVault' => [$frl, "yTokens(payoutBox) >= yTokens(SELF) + yTokens(closingVault)", "yTokens(payoutBox) >= yTokens(SELF)",
    "the deletion payout holds the vault's Y fees"],
  'P-poolBurn' => [$frl, "          closedToken._1 != poolNftId &&\n", "",
    'deletion burns the pool NFT (pool side)'],
  'P-provBurn' => [$frl, "          closedToken._1 != provisionToken &&\n", "",
    'deletion burns every provision token'],
  'V-poolBurn' => [$vault, "closeToken._1 != CONST_POOL_NFT && ", "",
    "the vault closes only when the pool NFT burns"],
  'V-closeOp' => [$vault, "CONTEXT.getVarFromInput[Byte](closingSlot, 0.toByte).getOrElse(-1.toByte) == 2.toByte &&", "true &&",
    'the vault closes only beside a pool liquidity op'],
  'S-floor' => [$stream, "bought.toBigInt * chunksLeft.toBigInt >= fill.toBigInt * chunkMin.toBigInt", "true",
    'a limit fill buys at least limitOut per limitIn'],
  'S-minFill' => [$stream, "(fill >= minFill || lastFill) && holdsLimit", "holdsLimit",
    'a limit fill but the last sells at least minFill'],
  'S-keepsRest' => [$stream, "      carryOut.value >= SELF.value - fillErg\n\n", "      true\n\n",
    "a limit order's next box keeps its ERG less the fill's"],
  'L-soldBy' => [$logic, "val limitFill = soldTerms.size == 10 && blake2b256(soldBox.propositionBytes) == CONST_STREAM_HASH",
    "val limitFill = false", "the logic reads a limit order's fill from its CTX(4)"],
  'L-mewOp' => [$logic, "(if (legKind < 2) 0 else 127).toByte", "0.toByte",
    "the logic never reads a Mew pool's Int CTX(0) as a Byte"],
  'L-onePerTx' => [$logic, "def onePerTx(singleKind: Int): Boolean = singleKind >= 2 && singleKind < 5",
    "def onePerTx(singleKind: Int): Boolean = singleKind >= 2", 'a Mew pool is not one per transaction'],
  'L-mewFee' => [$logic, "shapeFee <= (if (shapeKind == 5) 10000 else 1000)", "shapeFee <= 1000",
    'a Mew fee numerator runs to 10,000'],
  'X-ordersKept' => [$ext, " && ordersKept(plan)) {", ") {",
    'an external order keeps every order beside it at its floor'],
  'X-buyLitSizing' => [$builder, "meetsBeside(fill, BigInt(0)) && (buyLitX <= 0 || meetsBeside(fill, buyLitX))",
    "meetsBeside(fill, BigInt(0))", 'a limit fill is sized beside the LD2_BuyLit boxes'],
);

for my $id (split /\+/, $ids) {
  my $r = $reverts{$id} or die "unknown id $id\n";
  my ($rel, $from, $to, $what) = @$r;
  my $path = "$root/$rel";
  open my $in, '<:raw', $path or die "cannot read $path\n";
  local $/; my $text = <$in>; close $in;
  $text =~ s/\r\n/\n/g;
  my $count = () = $text =~ /\Q$from\E/g;
  die "$id: expected one match in $rel, found $count\n" unless $count == 1;
  $text =~ s/\Q$from\E/$to/;
  open my $out, '>:raw', $path or die "cannot write $path\n";
  print $out $text; close $out;
  print "reverted $id: $what\n";
}
