/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import useTranslate from "src/utility/localization";
import Page, { PageHeader } from "src/components/layoutV2/Page";
import EntityList from "src/components/entityListV2";
import {
  InlineNotification,
  TranslatedErrorInlineNotification,
} from "src/components/notificationsV2/InlineNotification";
import useModal, { useEntityModal } from "src/components/modalV2/useModal";
import { useClampPageNumber, usePagination } from "src/utility/api";
import { useQuery } from "@tanstack/react-query";
import { clusterVariableQueries } from "src/utility/api/cluster-variables/queries";
import PageEmptyState from "src/components/layoutV2/PageEmptyState";
import { AddModal } from "./modalsV2/add-modal";
import DeleteModal from "./modalsV2/DeleteModal";
import DetailsModal from "./modalsV2/DetailsModal";
import EditModal from "./modalsV2/EditModal";
import { usePollingReload } from "src/utility/hooks/usePollingReload";
import { type QueryClusterVariablesResponseBody } from "@camunda/camunda-api-zod-schemas/8.10";
import { useCallback } from "react";

export default function List({ isSaaS }: { isSaaS: boolean }) {
  const { t } = useTranslate("clusterVariables");
  const { pageParams, page, search, ...paginationCallbacks } = usePagination();
  const {
    data: clusterVariables,
    isLoading: loading,
    isSuccess: success,
    isPlaceholderData,
    refetch: reload,
    isFetching,
  } = useQuery(clusterVariableQueries.search(pageParams));

  const compareClusterVariables = useCallback(
    (current: QueryClusterVariablesResponseBody) => {
      const previous = clusterVariables?.items ?? [];
      if (previous.length !== current.items.length) {
        return true;
      }

      return previous.some((prev) => {
        const match = current.items.find(
          (curr) =>
            curr.name === prev.name &&
            curr.scope === prev.scope &&
            curr.tenantId === prev.tenantId,
        );
        if (!match) {
          return true;
        }
        return JSON.stringify(prev.value) !== JSON.stringify(match.value);
      });
    },
    [clusterVariables],
  );

  const { startPolling, pollingStatus, resetPollingStatus, isPolling } =
    usePollingReload<QueryClusterVariablesResponseBody>(
      reload,
      compareClusterVariables,
    );

  const isInitialLoad = loading && !isPolling;

  const reloadWithPolling = () => {
    startPolling();
  };

  const [addClusterVariable, addClusterVariableModal] = useModal(
    AddModal,
    reloadWithPolling,
    { isSaaS },
  );
  const [deleteClusterVariable, deleteClusterVariableModal] = useEntityModal(
    DeleteModal,
    reloadWithPolling,
  );
  const [viewClusterVariable, viewClusterVariableModal] = useEntityModal(
    DetailsModal,
    () => {},
  );
  const [editClusterVariable, editClusterVariableModal] = useEntityModal(
    EditModal,
    reloadWithPolling,
  );

  useClampPageNumber(
    page,
    paginationCallbacks.setPageNumber,
    clusterVariables?.page?.totalItems,
    isFetching,
  );

  const shouldShowEmptyState =
    success &&
    !isPlaceholderData &&
    !search &&
    !clusterVariables?.page?.totalItems;

  const pageHeader = (
    <PageHeader
      title={t("clusterVariables")}
      linkText={t("clusterVariables").toLowerCase()}
      docsLinkPath="/components/modeler/feel/cluster-variable/cluster-variable-overview/"
      shouldShowDocumentationLink={!shouldShowEmptyState}
    />
  );

  if (shouldShowEmptyState) {
    return (
      <Page>
        {pageHeader}
        <PageEmptyState
          resourceTypeTranslationKey={"clusterVariable"}
          docsLinkPath="/components/modeler/feel/cluster-variable/cluster-variable-overview/"
          handleClick={addClusterVariable}
        />
        {addClusterVariableModal}
      </Page>
    );
  }

  return (
    <Page>
      {pageHeader}
      <EntityList
        data={
          clusterVariables?.items.map((clusterVar) => {
            return {
              ...clusterVar,
              id: `${clusterVar.name}__${clusterVar.tenantId}`,
              value: clusterVar.value,
              scopeValue:
                clusterVar.scope === "GLOBAL"
                  ? t("clusterVariableScopeTypeGlobal")
                  : `${t("clusterVariableScopeTypeTenant")}: ${clusterVar.tenantId}`,
            };
          }) || []
        }
        headers={[
          { header: t("name"), key: "name", isSortable: true },
          { header: t("value"), key: "value" },
          { header: t("scope"), key: "scopeValue" },
        ]}
        addEntityLabel={t("createClusterVariable")}
        onAddEntity={addClusterVariable}
        loading={
          isInitialLoad ||
          (isPlaceholderData && !clusterVariables?.page?.totalItems)
        }
        menuItems={[
          {
            label: t("view"),
            onClick: ({ name, value }) => {
              viewClusterVariable({
                name,
                value,
              });
            },
          },
          {
            label: t("edit"),
            onClick: ({ name, value, scope, tenantId }) => {
              editClusterVariable({
                name,
                value,
                scope,
                tenantId,
              });
            },
          },
          {
            label: t("delete"),
            isDangerous: true,
            onClick: ({ name, scope, tenantId }) => {
              deleteClusterVariable({
                name,
                scope,
                tenantId,
              });
            },
          },
        ]}
        searchPlaceholder={t("searchByClusterVariableName")}
        searchKey="name"
        page={{ ...page, ...clusterVariables?.page }}
        {...paginationCallbacks}
      />
      {!loading && !success && (
        <TranslatedErrorInlineNotification
          title={t("clusterVariablesCouldNotLoad")}
          actionButton={{
            label: t("retry"),
            onClick: () => {
              void reload();
            },
          }}
        />
      )}
      {pollingStatus === "timeout" && (
        <InlineNotification
          kind="warning"
          title={t("clusterVariableUpdateTakingLonger")}
          actionButton={{
            label: t("retry"),
            onClick: () => {
              resetPollingStatus();
              void reload();
            },
          }}
        />
      )}
      {addClusterVariableModal}
      {deleteClusterVariableModal}
      {viewClusterVariableModal}
      {editClusterVariableModal}
    </Page>
  );
}
