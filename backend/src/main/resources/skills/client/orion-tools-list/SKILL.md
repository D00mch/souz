---
name: orion-tools-list
description: Discover tools and their input schemas supplied by a client channel.
metadata:
  souz.skill-id: orion.tools.list
  souz.transport: client-websocket
  souz.category: APPLICATIONS
  souz.timeout: PT30S
---

# Discover channel tools

Invoke `RunSkillCommand` with `skillId: "orion.tools.list"` and `arguments: {}`.
The current conversation channel is the default. For another device, select its `channelId` from the providing channels and include it in arguments.

The result is `{"tools":[{"name":"...","description":"...","parameters":{...}}]}`,
excluding this discovery tool. Discovery replaces the supplying channel's catalogue.
An empty list restores its declarations. Catalogues survive disconnects and backend restarts.
Only connected channels supply tools across this user's conversations. Equal definitions share
providers. Conflicts across connected channels hide the tool even with an explicit target.
Server control commands are hidden.

Discover an unknown intended channel before rejecting a capability or asking which device for
a local request. Refresh a completed catalogue only on request or when capabilities change.

Discover before delegating, then select the required returned Skill IDs for the child.
The discovery tool itself cannot be delegated. Invalid or failed discovery preserves the previous catalogue.
