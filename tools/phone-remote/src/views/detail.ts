import { navigationState, sessionState, sheetsState } from "../store/state";
import { renderSheetTarget } from "./player";
import { $ } from "./dom";

var current = "";
var previousScroll = 0;
var resolveReturnButton: (() => HTMLElement | null) | null = null;

export function detailParent(id: string){
  if (id === "import-source" || id === "import-sheet") return "sources";
  if (/^settings-(playback|display|discovery|data)$/.test(id)) return "settings";
  return "";
}

export function openDetail(id: string, getButton: () => HTMLElement | null, importSourceId?: string){
  if (detailParent(id) !== navigationState.tab) return;
  resolveReturnButton = getButton;
  history.replaceState(null, "", "#" + navigationState.tab);
  history.pushState({prismDetail:id, importSourceId:importSourceId}, "", "#" + id);
  showDetail(id);
}

export function showDetail(id: string){
  if (id === current) return;
  var main = document.querySelector(".main");
  if (current) $(current).hidden = true;
  var saved = sheetsState.savedImportDraft;
  if (current === "import-sheet" && saved){
    sheetsState.sheetImportSourceId = saved.sourceId;
    $("sheet-url").value = saved.url;
    $("sheet-name").value = saved.name;
    sheetsState.savedImportDraft = null;
  }
  if (id === "import-sheet"){
    // Keep only the shortcut's source in history. The ordinary draft stays in memory.
    var sourceId = history.state?.importSourceId;
    if (sourceId){
      sheetsState.savedImportDraft = {
        sourceId: sheetsState.sheetImportSourceId,
        url: $("sheet-url").value,
        name: $("sheet-name").value
      };
      sheetsState.sheetImportSourceId = sourceId;
      $("sheet-url").value = "";
      $("sheet-name").value = "";
    }
    if (sessionState.snapshot) renderSheetTarget(sessionState.snapshot);
  }
  if (id){
    if (!current) previousScroll = main.scrollTop;
    document.body.setAttribute("data-detail", id);
    $(id).hidden = false;
    main.scrollTop = 0;
    $(id).querySelector<HTMLElement>("h2").focus({preventScroll:true});
  } else {
    document.body.removeAttribute("data-detail");
    main.scrollTop = previousScroll;
    resolveReturnButton?.()?.focus({preventScroll:true});
    resolveReturnButton = null;
  }
  current = id;
}

export function bindDetailEvents(){
  function goBack(){
    if (!current) return;
    if (history.state && history.state.prismDetail === current) history.back();
    else {
      history.replaceState(null, "", "#" + detailParent(current));
      showDetail("");
    }
  }
  document.querySelectorAll<HTMLElement>("[data-open]").forEach(function(button){
    button.addEventListener("click", function(){
      openDetail(button.getAttribute("data-open"), function(){ return button; });
    });
  });
  document.querySelectorAll("[data-back]").forEach(function(button){ button.addEventListener("click", goBack); });
  document.addEventListener("keydown", function(event){
    if (event.key === "Escape" && current && !sheetsState.sheetOpen && $("plugin-replacement").hidden) goBack();
  });
}
