import { DurableObjectStorageClient, SiprexLedgerDO } from "./storageAdapter.mjs";
import { createSiprexWorkerApp } from "./workerApp.mjs";

export { SiprexLedgerDO };

export default {
  async fetch(request, env) {
    const ledgerId = env.SIPREX_LEDGER.idFromName("global-ledger-v1");
    const ledgerStub = env.SIPREX_LEDGER.get(ledgerId);
    const ledgerClient = new DurableObjectStorageClient(ledgerStub);
    const app = createSiprexWorkerApp({
      env,
      storage: ledgerClient,
      ledgerClient
    });
    return app.fetch(request);
  }
};
