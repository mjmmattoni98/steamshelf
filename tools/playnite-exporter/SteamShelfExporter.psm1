function GetGameMenuItems {
    param($getGameMenuItemsArgs)

    $item = New-Object Playnite.SDK.Plugins.ScriptGameMenuItem
    $item.Description = 'Copy game list for SteamShelf'
    $item.FunctionName = 'CopySteamShelfGameList'
    return $item
}

function CopySteamShelfGameList {
    param($scriptGameMenuItemActionArgs)

    $lines = foreach ($game in $scriptGameMenuItemActionArgs.Games) {
        $title = ([string]$game.Name -replace '[\x00-\x1f\x7f-\x9f]+', ' ').Trim()
        if ($title.Length -eq 0) { continue }

        if ($game.Playtime -gt 0) {
            $minutes = [Math]::Max(1, [Math]::Floor($game.Playtime / 60))
            $title + "`t" + $minutes.ToString([Globalization.CultureInfo]::InvariantCulture)
        } else {
            $title
        }
    }
    if ($lines) {
        Set-Clipboard -Value ($lines -join "`r`n")
    }
}
