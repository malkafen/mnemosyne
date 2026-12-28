package com.mnemosyne.app.sandbox;

import java.time.Duration;
import java.util.List;

interface LeaseStore {
  List<SandboxStore.Entry> all() throws Exception;

  boolean owns(Lease lease);

  SandboxStore.Entry find(String id) throws Exception;

  Lease runningGuest(String id) throws Exception;

  Lease extend(String id, Duration extra, Duration maximum) throws Exception;

  void verify(Lease lease) throws Exception;

  void destroy(Lease lease) throws Exception;
}
