// A page in the system portal: what each tenant has.
export async function mount(element, context) {
  const { tenants } = await context.api("/overview");
  const heading = document.createElement("h1");
  heading.textContent = "Sample overview";
  const list = document.createElement("ul");
  for (const tenant of tenants) {
    const row = document.createElement("li");
    row.textContent = `${tenant.name}: ${tenant.items}`;
    list.append(row);
  }
  element.append(heading, list);
}
