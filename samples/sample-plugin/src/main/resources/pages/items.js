// A page in the tenant portal: a list, and a form for users who may add items.
export function mount(element, context) {
  const heading = document.createElement("h1");
  heading.textContent = "Sample items";
  const list = document.createElement("ul");
  element.append(heading, list);

  async function load() {
    const { items } = await context.api("/items");
    list.replaceChildren(
      ...items.map((item) => {
        const row = document.createElement("li");
        row.textContent = item.text;
        return row;
      }),
    );
  }

  if (context.permissions.includes("sample:write")) {
    const form = document.createElement("form");
    const label = document.createElement("label");
    label.textContent = "New item ";
    const input = document.createElement("input");
    input.name = "text";
    input.required = true;
    label.append(input);
    const button = document.createElement("button");
    button.textContent = "Add";
    form.append(label, button);
    form.addEventListener("submit", async (event) => {
      event.preventDefault();
      try {
        await context.api("/items", { method: "POST", body: { text: input.value } });
        form.reset();
        await load();
        context.notify("success", "The item was added");
      } catch (error) {
        context.notify("error", error.message);
      }
    });
    element.append(form);
  }

  return load();
}
