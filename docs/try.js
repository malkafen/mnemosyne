const settings = document.querySelector("#settings");
const buttons = document.querySelectorAll("[data-copy]");
const statusText = document.querySelector("#copy-status");
const launcher = "java -jar mnemosyne-0.6.0.jar sandbox";
let statusTimer;

function updateCommands() {
  const { cpu, ram, ttl, task, keep } = settings.elements;
  const flags = `--os debian-13 --cpu ${cpu.value} --ram ${ram.value} --ttl ${ttl.value}`;
  const retain = keep.checked ? " --keep-on-failure" : "";
  document.querySelector("#preview").textContent = `${launcher} create ${flags} --dry-run`;
  document.querySelector("#run").textContent = `${launcher} run ${flags}${retain} -- ${task.value}`;
  document.querySelector("#script-note").hidden = !task.value.includes("test.sh");
  document.querySelector("#cleanup").textContent = keep.checked
    ? "On failure, the VM stays available for inspection and continues to use resources."
    : "The runner returns the guest exit code and removes the VM even on failure.";
  statusText.textContent = "";
}

async function copyCommand(button) {
  const command = document.getElementById(button.dataset.copy);
  try {
    await navigator.clipboard.writeText(command.textContent);
    statusText.textContent = button.dataset.copy === "run" ? "Run command copied." : "Capacity check copied.";
  } catch {
    const selection = window.getSelection();
    selection.selectAllChildren(command);
    statusText.textContent = "Copy the selected command using your browser.";
  }
  clearTimeout(statusTimer);
  statusTimer = setTimeout(() => { statusText.textContent = ""; }, 3500);
}

for (const button of buttons) {
  button.hidden = false;
  button.addEventListener("click", () => copyCommand(button));
}
settings.disabled = false;
settings.addEventListener("change", updateCommands);
updateCommands();
