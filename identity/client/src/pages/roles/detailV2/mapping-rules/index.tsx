/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC } from "react";
import { Trash2 } from "@camunda/design-system/icons";
import { useQuery } from "@tanstack/react-query";
import useTranslate from "src/utility/localization";
import { useClampPageNumber, usePagination } from "src/utility/api";
import { roleQueries } from "src/utility/api/roles/queries";
import EntityList from "src/components/entityListV2";
import { useEntityModal } from "src/components/modalV2";
import { ErrorInlineNotification } from "src/components/notificationsV2/InlineNotification";
import DeleteModal from "src/pages/roles/detailV2/mapping-rules/DeleteModal";
import AssignMappingRulesModal from "src/pages/roles/detailV2/mapping-rules/AssignMappingRulesModal.tsx";
import TabEmptyState from "src/components/layoutV2/TabEmptyState";
import { useListPollingReload } from "src/utility/hooks/useListPollingReload";

type MappingRulesProps = {
  roleId: string;
};

const MappingRules: FC<MappingRulesProps> = ({ roleId }) => {
  const { t } = useTranslate("roles");

  const { pageParams, page, ...paginationCallbacks } = usePagination();
  const {
    data: mappingRules,
    isLoading: loading,
    isSuccess: success,
    isPlaceholderData,
    refetch: reload,
    isFetching,
  } = useQuery({
    ...roleQueries.mappingRules(roleId, pageParams),
    select: (data) => ({
      ...data,
      items: data.items.map((rule) => ({ ...rule, id: rule.mappingRuleId })),
    }),
  });

  useClampPageNumber(
    page,
    paginationCallbacks.setPageNumber,
    mappingRules?.page?.totalItems,
    isFetching,
  );

  const isMappingRulesListEmpty =
    !mappingRules || mappingRules.page.totalItems === 0;
  const { startPolling } = useListPollingReload(
    reload,
    mappingRules?.items ?? [],
    "mappingRuleId",
    mappingRules?.page.totalItems,
  );

  const [assignMappingRules, assignMappingRulesModal] = useEntityModal(
    AssignMappingRulesModal,
    () => {},
    {
      assignedMappingRules: mappingRules?.items || [],
      onItemsAssigned: startPolling,
    },
  );
  const openAssignModal = () => assignMappingRules({ id: roleId });
  const [unassignMappingRule, unassignMappingRuleModal] = useEntityModal(
    DeleteModal,
    () => startPolling(-1),
    {
      roleId,
    },
  );

  if (!loading && !success)
    return (
      <ErrorInlineNotification
        title={t("somethingsWrong")}
        subtitle={t("unableToLoadResource", {
          resourceType: t("mappingRule").toLowerCase(),
        })}
        actionButton={{
          label: t("retry"),
          onClick: () => {
            void reload();
          },
        }}
      />
    );

  if (success && !isPlaceholderData && isMappingRulesListEmpty)
    return (
      <>
        <TabEmptyState
          childResourceTypeTranslationKey={"mappingRule"}
          parentResourceTypeTranslationKey={"role"}
          handleClick={openAssignModal}
          docsLinkPath="/components/admin/mapping-rules/"
        />
        {assignMappingRulesModal}
      </>
    );

  return (
    <>
      <EntityList
        data={mappingRules?.items}
        headers={[
          {
            header: t("mappingRuleId"),
            key: "mappingRuleId",
            isSortable: true,
          },
          { header: t("mappingRuleName"), key: "name", isSortable: true },
          { header: t("claimName"), key: "claimName", isSortable: true },
          { header: t("claimValue"), key: "claimValue", isSortable: true },
        ]}
        loading={loading || (isPlaceholderData && isMappingRulesListEmpty)}
        addEntityLabel={t("assignMappingRule")}
        onAddEntity={openAssignModal}
        searchPlaceholder={t("searchByMappingRuleId")}
        menuItems={[
          {
            label: t("remove"),
            icon: Trash2,
            isDangerous: true,
            onClick: unassignMappingRule,
          },
        ]}
        page={{ ...page, ...mappingRules?.page }}
        {...paginationCallbacks}
      />
      {assignMappingRulesModal}
      {unassignMappingRuleModal}
    </>
  );
};

export default MappingRules;
