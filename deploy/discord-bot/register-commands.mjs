// Tells Discord which slash commands exist (commands.json). Run once, and again after editing that file:
//   node register-commands.mjs
// It asks for the Bot Token, uses it for this one request and stores it nowhere.
import { readFileSync } from "node:fs";
import { createInterface } from "node:readline/promises";

const APPLICATION_ID = "1585002445145379028";
const SERVER_ID = "1554499090686156850";

const prompt = createInterface({ input: process.stdin, output: process.stdout });
const token = (await prompt.question("Bot Token: ")).trim();
prompt.close();

const response = await fetch(`https://discord.com/api/v10/applications/${APPLICATION_ID}/guilds/${SERVER_ID}/commands`, {
  method: "PUT",
  headers: { Authorization: `Bot ${token}`, "Content-Type": "application/json" },
  body: readFileSync(new URL("commands.json", import.meta.url)),
});
if (response.ok) console.log("OK:", (await response.json()).map((c) => `/${c.name}`).join(" "));
else {
  console.error(`Discord answered ${response.status}: ${await response.text()}`);
  process.exitCode = 1;
}
