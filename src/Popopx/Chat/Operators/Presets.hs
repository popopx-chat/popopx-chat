{-# LANGUAGE DataKinds #-}
{-# LANGUAGE DuplicateRecordFields #-}
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE OverloadedLists #-}
{-# LANGUAGE OverloadedStrings #-}

module Popopx.Chat.Operators.Presets where

import qualified Data.ByteString.Char8 as CB
import Data.List (nub)
import Data.List.NonEmpty (NonEmpty)
import qualified Data.List.NonEmpty as L
import qualified Data.Text as T
import Popopx.Chat.Operators
import Popopx.Chat.Operators.PresetNodes (PresetNode (..), PresetNodeHosts (..))
import Popopx.Chat.Protocol (mkRelayProfile)
import Popopx.Messaging.Agent.Env.SQLite (allRoles)
import Popopx.Messaging.Agent.Store.Entity
import Popopx.Messaging.Crypto (KeyHash)
import Popopx.Messaging.Encoding.String (strDecode)
import Popopx.Messaging.Protocol (ProtoServerWithAuth (..), ProtocolServer (..), ProtocolType (..), SMPServer, XFTPServerWithAuth)
import Popopx.Messaging.Transport.Client (TransportHost (..))

operatorPopopxChat :: NewServerOperator
operatorPopopxChat =
  ServerOperator
    { operatorId = DBNewEntity,
      operatorTag = Just OTSimplex,
      tradeName = "POPOPX Chat",
      legalName = Just "POPOPX",
      serverDomains = ["example.invalid"],
      conditionsAcceptance = CARequired Nothing,
      enabled = True,
      smpRoles = allRoles,
      xftpRoles = allRoles
    }

-- Please note: if any servers are removed from the lists below, they MUST be added here.
-- Otherwise previously created short links won't work.
--
-- !!! Also, if any servers need to be added, shortLinkPresetServers will need to be be split to two,
-- so that option used for restoring links is updated earlier, for backward/forward compatibility.
-- POPOPX only: upstream and third-party servers have been removed. Existing short links
-- to those servers will no longer resolve, but this is a deliberate cleanup to ship only
-- the example.invalid cluster by default.
allPresetServers :: NonEmpty SMPServer
allPresetServers =
  enabledPopopxChatSMPServers
    <> chatRelaySMPServers

-- A row listed here is re-compared against what the store already holds on EVERY app start
-- (Popopx.Chat `agentServers` -> `groupByOperator'` -> `updatedUserServers` -> `setUserServers'`), and
-- that comparison only sees the rows `serverDomains` routed into this operator's group. A preset row
-- whose hosts fall outside those domains is never found in the group, so it is re-emitted as DBNew and
-- `insertProtocolServer` INSERTs a second copy of a row that already exists:
-- `UNIQUE constraint failed: protocol_servers.user_id, protocol_servers.host, protocol_servers.port`,
-- an uncaught exception that escapes `newChatController` to the RTS, which prints it and exits - the app
-- dies on the launch after the one that stored the row, before the interface appears.
-- Every SMP host offered here must therefore be covered by `operatorPopopxChat.serverDomains`.
-- Upstream and third-party servers have been removed; POPOPX ships only its own cluster.
popopxChatSMPServers :: [NewUserServer 'PSMP]
popopxChatSMPServers = map (presetServer' True) (L.toList enabledPopopxChatSMPServers)

-- Please note: if any servers are removed from this list, they MUST be added to allPresetServers.
-- Otherwise previously created short links won't work.
--
-- !!! Also, if any servers need to be added, shortLinkPresetServers will need to be be split to two,
-- so that option used for restoring links is updated earlier, for backward/forward compatibility.
-- POPOPX's own production cluster, now spanning two independent domains for failover. Every address
-- carries an explicit `:443`: the whole cluster moved to the TLS port so that carrier networks that
-- block non-standard ports for cellular data cannot cut SMP off from mobile devices. A port-less SMP
-- address would be dialled on the native port (`defaultSMPPort` = 5223), which nobody listens on any
-- more. `presetDomains` still does NOT list these domains (Popopx.Chat): that mapping only rewrites
-- the dial for the preset path and must not change the transport this cluster negotiated.
enabledPopopxChatSMPServers :: NonEmpty SMPServer
enabledPopopxChatSMPServers =
  [ "smp://GYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU=@smp1.example.invalid,sasfftgfnmbvgjejmq5622ch4hwflyg4louluoefdpohmzhjmzu6izxg.onion:443",
    "smp://NnstsuV7iAOdee0Iz-XNiQ6qiRxZWqwPtg4UMp0BFGE=@smp2.example.invalid,g4puhdy5j4zga33b7yjef43hbp5vntvozdpndcx4pdxqa72q6kkzjsj2.onion:443",
    "smp://gFwYIGafzfT5NYRauqgw3FW11eyp3JYO4l9tb6RHyO4=@smp3.example.invalid,nntx2maat7p5g77g6vrryg4pwrvvwj3h34yqkx3douhfkj7kyna667qu.onion:443",
    "smp://MIyZUeyGqx-B4mOiDYh3vAQSYIqstEyVBygM9bWSEjQ=@smp4.example.invalid,wmvotfimh3v6j5jtgrhazbq3yrp5lwipuudz3z7dswsu45yixk7twxk5.onion:443",
    "smp://iH-qnYDGmAxKFcPznVZQi73_GeUd4LJA-YWCqumiv0Q=@smp5.example.invalid,4nymhc55mgoqng2kgmtlwfsze5cqutehoqcckb3vqap33wqrjsasgsyi.onion:443",
    "smp://ccZucglp4sc8syDAeUvDT4SEt_GsJaxYzT7LCi7i0P8=@smp6.example.invalid,3x34q7lui2nymfinvonpryphgisu7mll7iabxta2pvatjr2qxikvgdvg.onion:443",
    "smp://3gB1yRMpL1E42o74BKU736TSDhK8y6YWdVujQcRTIe4=@smp7.example.invalid,hrlyv3gejivt2o332gdc4pxtheoroadsrkknefrgjfdgu3b4qui2467f.onion:443",
    "smp://dznKMCDpwL_Ju59xo99jg5uh1MQinayrrIlXOlZ2LzA=@smp8.example.invalid,fkwezodci6fvhygm3nxql7cc3pnkakqirjlh3eri6nhpz4i6mh5st2a2.onion:443",
    "smp://E7pKkkrw38a57h88ydpNRafk1oAJpAnPqxzqK_7SLOI=@s1.example.invalid,meyw52lfcugqapagbo7nm5ikgjzombzkih7bykslzmsaahmaflg7elad.onion:443",
    "smp://HBLobH8XmPFxZNCInzQWIyymCH8s71iFkU5cI84Z7b0=@s2.example.invalid,o4ky3eyq65yvndmkoktlja62q7t7kjx5jhfu5hfbnpwj6xejzivam7qd.onion:443",
    "smp://jn_ms3ZLSHZqAdqwCejewvfZZVLp16hKHfNl0Mh7tVc=@s3.example.invalid,3bv6uljlmnubhbtisj6mqefxk7g77iib752n7xxod23urvamdcb2weyd.onion:443",
    "smp://-rcI4obL7JkNpjIEJrtp9PdCIfwYCa0fbEcj58YjDss=@s4.example.invalid,erx3guvvzuo7w7rlcdfmpx75z3l66o6q5plhud7575xyh77gswektlqd.onion:443",
    "smp://g1Sy1gZE_XSLThLmOp-R5E1AySz3gDbW4YrAfS0MVjA=@s5.example.invalid,kpabrbcvubyojll6qz4weakc7otw5hr3q2buptch4hfs7mehvj3l5kyd.onion:443"
  ]

-- Upstream and third-party server lists have been removed. POPOPX ships only its own
-- example.invalid cluster by default.

-- POPOPX's own XFTP servers, defined here rather than taken from the dependency's
-- `Popopx.FileTransfer.Client.Presets.defaultXFTPServers`: that list is a wire value held outside
-- this repo. The pinned commit (0c9141f9) names these same servers, so the two lists agree
-- today - this one stays so the servers the app ships are decided here even if the pin moves.
-- The port is load-bearing and now explicit: the file cluster listens on 443 like every other POPOPX
-- node, so an address completed without a port (which XFTP would dial on 443 by default anyway) and
-- one spelled `:443` both reach the same socket. It stays written out so the two lists below cannot
-- drift if the default ever changes.
popopxXFTPServers :: NonEmpty XFTPServerWithAuth
popopxXFTPServers =
  [ "xftp://bbSEYyZy6BOserMw5LJXcavk9Ugf3Cp-6vuyZjMwEB8=@xftp1.example.invalid,dymmy6diwtxdgvmafy2om2cib5apal426psbtwq2thmueu3fapnajlqp.onion:443",
    "xftp://Ur6zH3Sg9RH2y1FpNDN7jpiv6G-W44N5CbvMnYh5Kp4=@xftp6.example.invalid,u3yubac3cntt7oxtzzbept7w7avvaqxftvxmc3lppdbeprxma2jc2hjq.onion:443",
    "xftp://HHR08NBGN9fp0KhxUlCmYs9Gm1oGRT8xb60RyzErNjE=@xftp8.example.invalid,6xc27ngac43vaof773p7rs5iiz2lc3jh3pdjj26cig6qsgtybbdz5h43.onion:443",
    "xftp://ADNACGGvTB-Vq0zdFobUIWy6_uW5OuYN5hAxBZRCUzc=@x1.example.invalid,mnr66jx224btvgo64i4ff2do5oamzndxrhrdaz77hunqbiwehfbfgxqd.onion:443",
    "xftp://f-ia0_cgRPsw5YZ3Wwjn1tTt-TjXoiDhiohrqfghA4A=@x2.example.invalid,kyybfm6ecp2cijpdvtq2mdlkyq3kicijk62amatwnppfwp7rkuffwkad.onion:443"
  ]

-- Injected variants. The literals above stay the compiled placeholders: these replace, per row
-- and positionally, the clearnet domain of each template — and, when the private env supplied
-- one, the key hash as well. The placeholder pins are scrubs, not production values: master's
-- rows pair example.invalid hosts with arbitrary key hashes, so a build that injected hosts but
-- kept those pins would dial a real server and fail its TLS check. The real fingerprints exist
-- only in the git-ignored env (and the transient generated C), never in a tracked file.
-- Injection applies only when the injected list matches the template count; a host paired with
-- another server's key hash would silently dial the wrong TLS identity, so any disagreement
-- (missing tables, guard refusal, a stale env file) keeps the placeholder list for that kind.
setInjectedNode :: PresetNode -> ProtocolServer p -> ProtocolServer p
setInjectedNode PresetNode {nodeHost = h, nodeKeyHash = mkh} srv =
  case mkh >>= parsePinnedKeyHash of
    Just kh -> (setClearnetHost h srv) {keyHash = kh}
    Nothing -> setClearnetHost h srv

setClearnetHost :: String -> ProtocolServer p -> ProtocolServer p
setClearnetHost h srv = srv {host = fmap replace (host srv)}
  where
    replace = \case
      THDomainName _ -> THDomainName h
      other -> other

-- An unparsable pin keeps the template's placeholder instead of guessing: the row still dials
-- the injected host, and the TLS check fails loudly rather than against a wrong identity.
parsePinnedKeyHash :: String -> Maybe KeyHash
parsePinnedKeyHash s = either (const Nothing) Just (strDecode (CB.pack s))

enabledPopopxChatSMPServersWith :: PresetNodeHosts -> NonEmpty SMPServer
enabledPopopxChatSMPServersWith PresetNodeHosts {smpNodes = nodes} =
  case (L.nonEmpty nodes, length nodes == L.length enabledPopopxChatSMPServers) of
    (Just ns, True) -> L.zipWith setInjectedNode ns enabledPopopxChatSMPServers
    _ -> enabledPopopxChatSMPServers

popopxXFTPServersWith :: PresetNodeHosts -> NonEmpty XFTPServerWithAuth
popopxXFTPServersWith PresetNodeHosts {xftpNodes = nodes} =
  case (L.nonEmpty nodes, length nodes == L.length popopxXFTPServers) of
    (Just ns, True) -> L.zipWith (\srv n -> srv {protoServer = setInjectedNode n (protoServer srv)}) popopxXFTPServers ns
    _ -> popopxXFTPServers

popopxChatSMPServersWith :: PresetNodeHosts -> [NewUserServer 'PSMP]
popopxChatSMPServersWith = map (presetServer' True) . L.toList . enabledPopopxChatSMPServersWith

-- Relays are not part of the env contract (generate.py carries SMP and XFTP hosts only), so the
-- relay rows and their example.invalid links stay placeholders in every build.
allPresetServersWith :: PresetNodeHosts -> NonEmpty SMPServer
allPresetServersWith hosts = enabledPopopxChatSMPServersWith hosts <> chatRelaySMPServers

-- Every offered host must be covered by the operator's domains or the launch-after-next hits
-- the UNIQUE constraint explained above. matchingHost compares suffixes, so each injected host
-- covers itself; example.invalid stays for the relay rows and the fallback templates.
operatorPopopxChatWith :: PresetNodeHosts -> NewServerOperator
operatorPopopxChatWith PresetNodeHosts {smpNodes = nodes}
  | length nodes == L.length enabledPopopxChatSMPServers =
      operatorPopopxChat {serverDomains = nub (map (T.pack . nodeHost) nodes <> serverDomains operatorPopopxChat)}
  | otherwise = operatorPopopxChat

-- The cluster's chat relays. A relay is a different transport from an SMP server, so none of these
-- addresses is offered to new users as an SMP server; each appears in chatRelaySMPServers below, where
-- it makes a link already published on that host resolvable.
-- Presetting a relay needs its short link contact `https://<host>/r#<LinkKey>`; that key is minted by
-- the relay process when the link is created - it is in neither repository - so the value below is the
-- published one. Its `?c=` is the relay's server identity (popopxmq `ProtocolServer.keyHash`, the CA
-- fingerprint) and must stay equal to the key before `@` in `chatRelaySMPServers` below.
-- A short link without the `/r#<key>` part is not a `ShortLinkContact` at all: `strDecode` refuses it
-- and the `either error id` below would abort the start, so every entry needs a complete link.
popopxChatRelays :: [NewUserChatRelay]
popopxChatRelays =
  [ presetChatRelay True (mkRelayProfile "POPOPX Relay 1" Nothing) ["example.invalid"] (either error id $ strDecode "https://relay1.example.invalid/r#qiH7Db_WeNV1jxw-7Yd4PXEiAfYZeu9SNveba3nDcnc?p=443&c=TkrBIZ6J-sYLdISpzpQY6L_793fqwhiGyOq-V7dsGlI"),
    presetChatRelay True (mkRelayProfile "POPOPX Relay 2" Nothing) ["example.invalid"] (either error id $ strDecode "https://relay2.example.invalid/r#EjCwEhKrRr5oDwKAKgNpIsWJm8UigEVGhotQdqC0D5k?h=wqawybsbn3s7gik7hwog6opduusohprmupjlnopmvsrwfckado253iqd.onion&p=443&c=oCqWShtjzulfIHESIWLkEF3voivQGiHSuSSL3LtFceY"),
    presetChatRelay True (mkRelayProfile "POPOPX Relay 3" Nothing) ["example.invalid"] (either error id $ strDecode "https://r1.example.invalid/r#wS1YuSQE2R23P-MLNnlf8ED4RXW3f_gvzuradxwPlPs?h=espab33gd7hkjmbnnh54s5dzjtpy7qfsloaivnsbet5qlo3djiqbemid.onion&p=443&c=6ZV_AmF3fIGBLEwmlXz4H9kJyNcfKq09foDE55UN-NI")
  ]

-- A relay's SMP address belongs in allPresetServers as well as in popopxChatRelays above,
-- because it is what makes a link already published on that host resolvable: a short link carries the
-- host and the contact key only, and `restoreShortLink` fills in the server key and port from this list
-- alone (popopxmq Agent/Protocol `findPresetServer` compares the FIRST host, so the public host is
-- written first). The port is load-bearing for the same reason: 443 is the relay's port, not the
-- SMP default, so an address completed without it is dialled to the wrong socket.
chatRelaySMPServers :: NonEmpty SMPServer
chatRelaySMPServers =
  [ "smp://WpoyB0gDgUKNqHEBAzsgZcMCcq7ZJOP57PVsNlYj1TY=@relay1.example.invalid,tixyvyyzdzdkpe6ck4emkxou3t6wiucgqasste3e2qemcztgntjfqi6g.onion:443",
    "smp://oCqWShtjzulfIHESIWLkEF3voivQGiHSuSSL3LtFceY=@relay2.example.invalid,wqawybsbn3s7gik7hwog6opduusohprmupjlnopmvsrwfckado253iqd.onion:443",
    "smp://6ZV_AmF3fIGBLEwmlXz4H9kJyNcfKq09foDE55UN-NI=@r1.example.invalid,espab33gd7hkjmbnnh54s5dzjtpy7qfsloaivnsbet5qlo3djiqbemid.onion:443"
  ]

-- Flux operator removed: POPOPX ships only its own example.invalid cluster.
