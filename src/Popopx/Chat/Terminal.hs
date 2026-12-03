{-# LANGUAGE CPP #-}
{-# LANGUAGE DuplicateRecordFields #-}
{-# LANGUAGE FlexibleContexts #-}
{-# LANGUAGE NamedFieldPuns #-}
{-# LANGUAGE OverloadedLists #-}
{-# LANGUAGE OverloadedStrings #-}

module Popopx.Chat.Terminal where

import Control.Monad
import qualified Data.List.NonEmpty as L
import Popopx.Chat (defaultChatConfig)
import Popopx.Chat.Controller
import Popopx.Chat.Core
import Popopx.Chat.Help (chatWelcome)
import Popopx.Chat.Library.Commands (_defaultNtfServers)
import Popopx.Chat.Operators
import Popopx.Chat.Operators.Presets (operatorPopopxChat, popopxXFTPServers, popopxChatRelays)
import Popopx.Chat.Options
import Popopx.Chat.Terminal.Input
import Popopx.Chat.Terminal.Output
import Popopx.Messaging.Client (NetworkConfig (..), SMPProxyFallback (..), SMPProxyMode (..), defaultNetworkConfig)
import Popopx.Messaging.Util (raceAny_)
#if !defined(dbPostgres)
import Control.Exception (handle, throwIO)
import qualified Data.ByteArray as BA
import qualified Data.Text as T
import Data.Text.Encoding (encodeUtf8)
import Database.SQLite.Simple (SQLError (..))
import qualified Database.SQLite.Simple as DB
import Popopx.Chat.Options.DB
import System.IO (hFlush, hSetEcho, stdin, stdout)
#endif

terminalChatConfig :: ChatConfig
terminalChatConfig =
  defaultChatConfig
    { presetServers =
        PresetServers
          { operators =
              [ PresetOperator
                  { operator = Just operatorPopopxChat,
                    smp =
                      map
                        (presetServer True)
                        [ "smp://GYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU=@smp1.example.invalid,sasfftgfnmbvgjejmq5622ch4hwflyg4louluoefdpohmzhjmzu6izxg.onion:443",
                          "smp://NnstsuV7iAOdee0Iz-XNiQ6qiRxZWqwPtg4UMp0BFGE=@smp2.example.invalid,g4puhdy5j4zga33b7yjef43hbp5vntvozdpndcx4pdxqa72q6kkzjsj2.onion:443",
                          "smp://gFwYIGafzfT5NYRauqgw3FW11eyp3JYO4l9tb6RHyO4=@smp3.example.invalid,nntx2maat7p5g77g6vrryg4pwrvvwj3h34yqkx3douhfkj7kyna667qu.onion:443"
                        ],
                    useSMP = 3,
                    xftp = map (presetServer True) $ L.toList popopxXFTPServers,
                    useXFTP = 3,
                    chatRelays = popopxChatRelays,
                    useChatRelays = 0
                  }
              ],
            ntf = _defaultNtfServers,
            netCfg =
              defaultNetworkConfig
                { smpProxyMode = SPMUnknown,
                  smpProxyFallback = SPFAllowProtected
                }
          },
      deviceNameForRemote = "POPOPX CLI"
    }

popopxChatTerminal :: WithTerminal t => ChatConfig -> ChatOpts -> t -> IO ()
popopxChatTerminal cfg options t = run options
  where
#if defined(dbPostgres)
    run opts =
      popopxChatCore cfg opts $ \u cc -> do
        ct <- newChatTerminal t opts
        when (firstTime cc) . printToTerminal ct $ chatWelcome u
        runChatTerminal ct cc opts
#else
    run opts@ChatOpts {coreOptions = coreOptions@CoreChatOpts {dbOptions}} =
      handle checkDBKeyError . popopxChatCore cfg opts $ \u cc -> do
        ct <- newChatTerminal t opts
        when (firstTime cc) . printToTerminal ct $ chatWelcome u
        runChatTerminal ct cc opts
      where
        checkDBKeyError :: SQLError -> IO ()
        checkDBKeyError e = case sqlError e of
          DB.ErrorNotADatabase -> do
            putStrLn $ "Database file is invalid or " <> if BA.null (dbKey dbOptions) then "encrypted." else "you passed an incorrect encryption key."
            run =<< getKeyOpts
          _ -> throwIO e
        getKeyOpts :: IO ChatOpts
        getKeyOpts = do
          putStr "Enter database encryption key (Ctrl-C to exit):"
          hFlush stdout
          hSetEcho stdin False
          key <- getLine
          hSetEcho stdin True
          putStrLn ""
          pure opts {coreOptions = coreOptions {dbOptions = dbOptions {dbKey = BA.convert $ encodeUtf8 $ T.pack key}}}
#endif

runChatTerminal :: ChatTerminal -> ChatController -> ChatOpts -> IO ()
runChatTerminal ct cc opts = raceAny_ [runTerminalInput ct cc, runTerminalOutput ct cc opts, runInputLoop ct cc]
